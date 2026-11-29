package com.gentics.mesh.core.jobs;

import static com.gentics.mesh.core.rest.error.Errors.error;
import static com.gentics.mesh.core.rest.job.JobStatus.COMPLETED;
import static com.gentics.mesh.core.rest.job.JobStatus.FAILED;
import static com.gentics.mesh.core.rest.job.JobStatus.STARTING;
import static com.gentics.mesh.core.rest.job.JobStatus.UNKNOWN;
import static io.netty.handler.codec.http.HttpResponseStatus.BAD_REQUEST;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import javax.inject.Inject;
import javax.inject.Singleton;

import com.gentics.mesh.core.data.job.HibJob;
import com.gentics.mesh.core.db.CommonTx;
import com.gentics.mesh.core.db.Database;
import com.gentics.mesh.core.rest.job.JobType;
import com.gentics.mesh.tracing.MeshTracing;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.reactivex.Completable;
import io.reactivex.CompletableSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * This class is responsible for fetching all jobs and running them
 */
@Singleton
public class JobProcessorImpl implements JobProcessor {

	public static final Logger log = LoggerFactory.getLogger(JobProcessorImpl.class);

	final Map<JobType, SingleJobProcessor> jobProcessors;
	private Database db;

	private boolean processing = false;

	@Inject
	public JobProcessorImpl(Map<JobType, SingleJobProcessor> jobProcessors, Database db) {
		this.jobProcessors = jobProcessors;
		this.db = db;
	}

	@Override
	public Completable process() {
		List<Completable> jobsActions = getJobsToExecute().stream()
				.map(this::process)
				.collect(Collectors.toList());

		return Completable.concat(jobsActions).doOnSubscribe(d -> {
			processing = true;
		}).doAfterTerminate(() -> {
			processing = false;
		});
	}

	@Override
	public boolean isProcessing() {
		return processing;
	}

	private List<? extends HibJob> getJobsToExecute() {
		return db.tx((tx) -> {
			return tx.jobDao().findAll().stream()
					// Don't execute failed or completed jobs again
					.filter(job -> !(job.hasFailed() || (job.getStatus() == COMPLETED || job.getStatus() == FAILED || job.getStatus() == UNKNOWN)))
					.collect(Collectors.toList());
		});
	}

	private Completable process(HibJob job) {
		// each job is traced in a trace of its own (the span is named after the type, once it is known)
		return MeshTracing.traceBackground("Job", Attributes.of(MeshTracing.JOB_UUID, job.getUuid()), Completable.defer(() -> {
			HibJob startedJob = db.tx(() -> {
				log.info("Processing job {" + job.getUuid() + "}");
				job.setStartTimestamp();
				job.setStatus(STARTING);
				job.setNodeName();
				return CommonTx.get().jobDao().mergeIntoPersisted(job);
			});

			return processTask(startedJob);
		}));
	}

	private CompletableSource processTask(HibJob job) {
		JobType jobType = db.tx((tx) -> {
			JobType type = job.getType();
			if (type == null) {
				throw error(BAD_REQUEST, "JobType with id {" + job.getUuid() + "} has null type.");
			}

			return type;
		});
		Span.current().updateName("Job " + jobType.name()).setAttribute(MeshTracing.JOB_TYPE, jobType.name());

		SingleJobProcessor jobProcessor = jobProcessors.get(jobType);
		if (jobProcessor == null) {
			throw new RuntimeException("Do not know how to process jobs of type {" + jobType + "}");
		}
		return jobProcessor.process(job);
	}
}
