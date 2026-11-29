package com.gentics.mesh.tracing.e2e;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import io.vertx.core.json.JsonObject;

/**
 * Minimal HTTP/1.1 client on a plain socket.
 *
 * <p>
 *     The OpenTelemetry agent does not instrument plain sockets, so requests sent with this client carry no
 *     {@code traceparent} header unless the test adds one. Requests sent with an instrumented client (e.g. the Mesh REST
 *     client of the test) would carry the context of a client span of the test JVM.
 * </p>
 */
public final class RawHttp {
	private RawHttp() {
	}

	/**
	 * Send a GET request
	 * @param port port on localhost
	 * @param path path (with query string)
	 * @param headers additional request headers as name/value pairs
	 * @return response
	 */
	public static Response get(int port, String path, String... headers) {
		return request(port, "GET", path, (byte[]) null, headers);
	}

	/**
	 * Log in to Mesh
	 * @param port port on localhost
	 * @param username user name
	 * @param password password
	 * @return token for the Authorization header
	 */
	public static String login(int port, String username, String password) {
		Response login = json(port, "POST", "/api/v2/auth/login", new JsonObject().put("username", username).put("password", password).encode());
		if (login.status() != 200) {
			throw new IllegalStateException("Login failed with status " + login.status() + ": " + login.body());
		}
		return new JsonObject(login.body()).getString("token");
	}

	/**
	 * Add the Authorization header with the token to the request headers
	 * @param token token
	 * @param headers other headers as name/value pairs
	 * @return headers
	 */
	public static String[] auth(String token, String... headers) {
		List<String> all = new ArrayList<>(List.of(headers));
		all.add("Authorization");
		all.add("Bearer " + token);
		return all.toArray(new String[0]);
	}

	/**
	 * Send a request with a JSON body
	 * @param port port on localhost
	 * @param method request method
	 * @param path path (with query string)
	 * @param json JSON body, may be null
	 * @param headers additional request headers as name/value pairs
	 * @return response
	 */
	public static Response json(int port, String method, String path, String json, String... headers) {
		String[] all = new String[headers.length + 2];
		all[0] = "Content-Type";
		all[1] = "application/json";
		System.arraycopy(headers, 0, all, 2, headers.length);
		return request(port, method, path, json != null ? json.getBytes(StandardCharsets.UTF_8) : null, all);
	}

	/**
	 * Send a request and read the whole response
	 * @param port port on localhost
	 * @param method request method
	 * @param path path (with query string)
	 * @param body request body, may be null
	 * @param headers additional request headers as name/value pairs
	 * @return response
	 */
	public static Response request(int port, String method, String path, byte[] body, String... headers) {
		try (Socket socket = new Socket("localhost", port)) {
			socket.setSoTimeout(30_000);

			StringBuilder request = new StringBuilder();
			request.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
			request.append("Host: localhost:").append(port).append("\r\n");
			boolean connectionHeader = false;
			for (int i = 0; i + 1 < headers.length; i += 2) {
				request.append(headers[i]).append(": ").append(headers[i + 1]).append("\r\n");
				connectionHeader |= "Connection".equalsIgnoreCase(headers[i]);
			}
			if (!connectionHeader) {
				request.append("Connection: close\r\n");
			}
			if (body != null) {
				request.append("Content-Length: ").append(body.length).append("\r\n");
			}
			request.append("\r\n");

			OutputStream out = socket.getOutputStream();
			out.write(request.toString().getBytes(StandardCharsets.UTF_8));
			if (body != null) {
				out.write(body);
			}
			out.flush();

			InputStream in = new BufferedInputStream(socket.getInputStream());
			String statusLine = readLine(in);
			if (statusLine == null) {
				throw new IOException("No response for " + method + " " + path);
			}
			int status = Integer.parseInt(statusLine.split(" ")[1]);

			Map<String, List<String>> responseHeaders = new LinkedHashMap<>();
			String line;
			while ((line = readLine(in)) != null && !line.isEmpty()) {
				int index = line.indexOf(':');
				if (index > 0) {
					responseHeaders.computeIfAbsent(line.substring(0, index).trim().toLowerCase(Locale.ROOT), k -> new ArrayList<>())
						.add(line.substring(index + 1).trim());
				}
			}

			String responseBody = "";
			if (status != 101) {
				// read the body until the server closes the connection
				byte[] bytes = in.readAllBytes();
				List<String> encoding = responseHeaders.getOrDefault("transfer-encoding", List.of());
				responseBody = new String(encoding.contains("chunked") ? dechunk(bytes) : bytes, StandardCharsets.UTF_8);
			}

			return new Response(status, responseHeaders, responseBody);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/**
	 * Read a line terminated by CRLF
	 * @param in input stream
	 * @return line without the terminator or null at the end of the stream
	 * @throws IOException
	 */
	private static String readLine(InputStream in) throws IOException {
		ByteArrayOutputStream line = new ByteArrayOutputStream();
		int b;
		while ((b = in.read()) >= 0) {
			if (b == '\n') {
				byte[] bytes = line.toByteArray();
				int length = bytes.length > 0 && bytes[bytes.length - 1] == '\r' ? bytes.length - 1 : bytes.length;
				return new String(bytes, 0, length, StandardCharsets.ISO_8859_1);
			}
			line.write(b);
		}
		return line.size() > 0 ? line.toString(StandardCharsets.ISO_8859_1) : null;
	}

	/**
	 * Decode a body with the chunked transfer encoding
	 * @param bytes encoded body
	 * @return decoded body
	 */
	private static byte[] dechunk(byte[] bytes) {
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		int pos = 0;
		while (pos < bytes.length) {
			int lineEnd = pos;
			while (lineEnd < bytes.length && bytes[lineEnd] != '\r') {
				lineEnd++;
			}
			String sizeLine = new String(bytes, pos, lineEnd - pos, StandardCharsets.ISO_8859_1).split(";")[0].trim();
			int size = Integer.parseInt(sizeLine, 16);
			if (size == 0) {
				break;
			}
			int start = lineEnd + 2;
			body.write(bytes, start, size);
			pos = start + size + 2;
		}
		return body.toByteArray();
	}

	/**
	 * Response status, headers and body
	 * @param status status code
	 * @param headers headers (names in lower case)
	 * @param body body (empty for a protocol switch)
	 */
	public record Response(int status, Map<String, List<String>> headers, String body) {
		/**
		 * Get the first value of the header
		 * @param name header name
		 * @return value or null
		 */
		public String header(String name) {
			List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
			return values == null || values.isEmpty() ? null : values.get(0);
		}
	}
}
