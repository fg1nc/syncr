/**
 * The Dropbox provider (SYN-023) on the official Java SDK: objects are
 * files under {@code <root>/<namespace>/<name>} in the user's Dropbox,
 * uploaded with write mode {@code add} so an existing name is never
 * overwritten (a race compares bytes), listed with cursor pagination, and
 * watched with {@code list_folder/longpoll}, the one backend that tells a
 * client about changes without polling. Authorization is the OAuth code
 * flow with PKCE (the web UI or {@code syncr dropbox login}), with the
 * Dropbox app syncr ships with or one of the person's own; only the refresh
 * token is kept, as a credential, and the SDK mints short-lived access tokens from
 * it. Rate limits are honoured through the SDK's retry with backoff.
 */
package io.fginc.syncr.storage.dropbox;
