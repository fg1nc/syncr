/**
 * The SFTP provider (SYN-035): the filesystem layout, {@code <root>/<namespace>/<name>},
 * on a remote host over SSH. Uploads land in a temporary name beside the
 * object and are renamed into place; an SFTP rename does not replace an
 * existing name, so a name that already holds different bytes is refused
 * and identical bytes are a confirmed retry. The server's host key must be
 * in the known-hosts file and an unknown host is rejected; a session never
 * learns one. {@link io.fginc.syncr.storage.sftp.HostKeys} is the
 * separate path by which a person can be shown the key a server offers and
 * add it themselves. Passwords and key passphrases travel as
 * {@code Credentials}, never in the persisted configuration. Built on
 * Apache MINA SSHD.
 */
package io.fginc.syncr.storage.sftp;
