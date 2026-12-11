FROM eclipse-temurin:17-alpine AS eclipse-temurin-upgraded

RUN apk upgrade --no-cache

FROM eclipse-temurin-upgraded

ENV MESH_AUTH_KEYSTORE_PATH=/keystore/keystore.jks
ENV MESH_PLUGIN_DIR=/plugins
ENV MESH_BINARY_DIR=/uploads
ENV MESH_TEMP_DIR=/tmpq
ENV HOME=/mesh
ENV JAVA_TOOL_OPTIONS="-Xms512m -Xmx512m"
ENV OTEL_JAVAAGENT_EXTENSIONS=/mesh/opentelemetry-mesh-extension.jar
ENV OTEL_TRACES_SAMPLER=gentics_mesh
ENV OTEL_INSTRUMENTATION_HTTP_SERVER_CAPTURE_REQUEST_HEADERS=X-Request-Id
ENV OTEL_INSTRUMENTATION_HIBERNATE_ENABLED=false

EXPOSE 8080
EXPOSE 8443
EXPOSE 8081

USER root
RUN adduser -D -u 1000 -G root -h /mesh mesh && \
    mkdir /uploads   && chown 1000:0 /uploads  -R && chmod 770 /uploads  && \
    mkdir /plugins   && chown 1000:0 /plugins  -R && chmod 770 /plugins  && \
    mkdir /keystore  && chown 1000:0 /keystore -R && chmod 770 /keystore && \
    mkdir /config    && chown 1000:0 /config   -R && chmod 770 /config && ln -s /config /mesh/config && \
    mkdir /mesh/data && \
    mkdir -p /mesh/elasticsearch/data && \
    chown 1000:0 /mesh -R && \
    chmod 770 /mesh -R && \
    apk update && apk add rsync curl iputils busybox-extras tar nano && rm -rf /var/cache/apk/*
ADD --chown=1000:0 ./live.sh /mesh/live.sh
ADD --chown=1000:0 ./target/mesh-server*jar /mesh/mesh.jar
ADD --chown=1000:0 ./target/opentelemetry-javaagent.jar /mesh/opentelemetry-javaagent.jar
ADD --chown=1000:0 ./target/opentelemetry-mesh-extension.jar /mesh/opentelemetry-mesh-extension.jar
ADD --chown=1000:0 ./entrypoint.sh /mesh/

RUN chmod u+x,g+x /mesh/entrypoint.sh

USER mesh
WORKDIR /mesh
VOLUME /mesh/elasticsearch/data
VOLUME /uploads
VOLUME /plugins
VOLUME /keystore
VOLUME /config

ENTRYPOINT ["/mesh/entrypoint.sh"]
HEALTHCHECK --start-period=60s --interval=10s --retries=2 CMD ["sh", "live.sh"]