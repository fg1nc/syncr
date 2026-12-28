/**
 * The filesystem reference provider (SYN-011). Objects are files under
 * {@code <root>/<namespace>/<name>}. It implements exactly the minimum
 * contract plus {@code delete} and reports nothing else, and it never relies
 * on the engine assuming more: uploads land in a temporary file and get their
 * final name by an operation that never replaces an existing one, a name with
 * different bytes is refused, reads are bounded. That operation is a hard link,
 * and on a volume without hard links (exFAT, FAT, some network mounts) a rename
 * under an exclusively created claim file. Hidden names are excluded from
 * listings, so a partial upload, a temporary file left beside its object or a
 * claim is never mistaken for an object. Any {@code .tmp-} file that no running
 * writer owns can be deleted. Mounted network storage is still a
 * weak store and is tested separately.
 */
package io.fginc.syncr.storage.local;
