/**
 * The syncr command line (ADR-021, picocli). The command tree is the one the
 * README describes; every command is implemented. Secrets are only ever
 * read through interactive options or files, never from arguments, so they
 * cannot land in shell history or process listings.
 */
package io.fginc.syncr.cli;
