/**
 * The HTTPS WebDAV provider (SYN-020): objects are resources under
 * {@code <url>/<namespace>/<name>}, listed with {@code PROPFIND Depth: 1},
 * read with GET and written with a single PUT guarded by
 * {@code If-None-Match: *} so an existing name is never overwritten; when
 * two writers race, the loser compares bytes, and a shorter resource that
 * is a prefix of what we hold is an interrupted upload and is completed.
 * No LOCK, MOVE or ETag semantics are relied on. Multi-status bodies are
 * parsed by a bounded, entity-free XML parser and every entry's own status
 * is inspected. HTTPS is required unless {@code allowHttp} is set for a
 * loopback test server; a private CA is trusted through {@code trustStore};
 * the system proxy applies, or {@code proxy=host:port}. Built on the JDK's
 * {@code java.net.http} client, no dependency. Interoperability with Nextcloud
 * and Apache httpd {@code mod_dav} is SYN-021 ({@code docker/compose.yaml}).
 */
package io.fginc.syncr.storage.webdav;
