/**
 * The FTPS and FTP provider (SYN-022) over Commons Net: objects are files
 * under {@code <root>/<namespace>/<name>}, binary mode, passive/EPSV data
 * connections, bounded timeouts, uploads to a temporary name renamed into
 * place (a name already there is compared byte for byte first: identical
 * is a retry, a shorter prefix is an interrupted upload to finish,
 * anything else is refused). FTPS is explicit TLS with hostname
 * verification and a protected data channel, and a server that will not
 * negotiate TLS is refused rather than fallen back to plain FTP; plain FTP
 * exists only as an explicit legacy setting. A dropped connection is
 * reopened once and the operation retried.
 */
package io.fginc.syncr.storage.ftp;
