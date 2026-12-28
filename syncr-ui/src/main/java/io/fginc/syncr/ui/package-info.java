/**
 * The daemon's web UI (SYN-037): a static single page and a REST API on
 * the loopback interface only. Native clients authenticate with a token.
 * The browser exchanges a one-use code for an origin-scoped session
 * held in its tab. Every state-changing request must also carry a custom
 * header, which a page on another origin cannot add without a CORS
 * preflight that this server never grants. Nothing here binds beyond
 * 127.0.0.1 and no secret (passphrase, provider credential) is ever
 * returned; ADR-020 stands.
 *
 * <p>An operator who publishes this loopback server to a private network
 * through a local reverse proxy names that proxy's origin with
 * {@code --ui-origin} and gives that address a password with
 * {@code --ui-password-file}; without one the daemon refuses to start.
 * That published entrance opens with the password and never with the
 * token, which stays the credential of whoever can read the configuration
 * directory. Which entrance a request arrived at is read from headers the
 * client controls, and safely so: it selects which secret is demanded,
 * never grants one. The bind stays 127.0.0.1 and the proxy owns the
 * transport and its encryption.
 */
package io.fginc.syncr.ui;
