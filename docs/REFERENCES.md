# Sources and Syncany inspiration

Primary references reviewed for the initial roadmap on 2026-09-13. Source facts below are separate from syncr’s proposed decisions. This is a new implementation plan, not a fork or a compatibility specification.

## Syncany

[Syncany’s repository](https://github.com/syncany/syncany) describes a Java storage-independent synchronization application and is archived. Its source license is GPLv3; this draft uses architectural ideas and does not copy implementation code. The owner must choose syncr’s license before implementation contributions and separately assess any future source reuse.

[The concepts documentation](https://syncany.readthedocs.io/en/latest/concepts.html) explains encrypted data containers, metadata deltas and vector-clock database history. It also documents timestamp-based handling of competing database versions. syncr keeps the broad separation of local state, encrypted repository data and storage adapters, while proposing explicit preservation of conflicting file versions.

[The security documentation](https://syncany.readthedocs.io/en/latest/security.html) distinguishes untrusted storage/network from trusted local clients and describes encryption of both content and metadata. It is a historical reference, not an instruction to reproduce its exact key derivation or cipher choices.

[The author’s thesis](https://www.philippheckel.com/files/syncany-heckel-thesis.pdf) provides additional design background, including the transfer-cost motivation for packing small chunks. syncr starts with fixed physical objects and measures the cost of later packing rather than assuming the same format.

| Design area | Lesson / syncr proposal |
| --- | --- |
| Client and remote responsibilities | Keep synchronization intelligence and readable metadata on clients; store encrypted records remotely |
| Causality | Preserve concurrent versions; require exact parent ancestry before discarding a path head |
| Data layout | Use fixed wire-size objects including padded metadata, with an explicit overhead budget |
| Local state | Use durable H2 transactions plus separate filesystem recovery journals |
| Transport | Maintain a small independently tested provider contract |
| Security | State metadata leakage, bootstrap trust and rollback limitations explicitly |
| Maintenance | Keep history until safe offline-client and writer-fencing rules exist |
| Sharing | Encrypt the link that carries joining material under the repository password and publish only the salt, so it can travel over a channel nobody trusts ([security](https://syncany.readthedocs.io/en/latest/security.html)); syncr applies this to discovery offers (ADR-057), whose invite carries no storage credentials in the first place |

## Causality and authenticated formats

- [File Synchronization with Vector Time Pairs](https://publications.csail.mit.edu/lcs/pubs/pdf/MIT-LCS-TM-650.pdf): research background for modification/synchronization histories and conflict handling.
- [Dotted Version Vectors](https://arxiv.org/abs/1011.5808): research on representing precise causal context; an alternative to evaluate, not a claim that syncr already implements that algorithm.
- [RFC 5116](https://www.rfc-editor.org/info/rfc5116/): authenticated-encryption interface and security requirements.
- [RFC 5869](https://www.rfc-editor.org/info/rfc5869/): HKDF extract/expand key derivation.
- [RFC 9106](https://www.rfc-editor.org/info/rfc9106/): Argon2 and password-based derivation test vectors.
- [RFC 8032](https://www.rfc-editor.org/info/rfc8032/): Ed25519 signatures, which prove which device wrote each record.
- [Java Cipher API](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/javax/crypto/Cipher.html): supported transformations, AEAD handling and nonce uniqueness requirements.

## Java and local persistence

- [WatchService contract](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/nio/file/WatchService.html): overflow, incomplete application writes and platform-dependent event behavior.
- [ServiceLoader contract](https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/util/ServiceLoader.html): Java provider discovery.
- [inotify(7)](https://man7.org/linux/man-pages/man7/inotify.7.html): per-user watch and instance limits that bound recursive registration on Linux.
- [H2 features](https://h2database.com/html/features.html): embedded behavior and operational constraints.
- [H2 WRITE_DELAY](https://h2database.com/html/commands.html#set_write_delay) and [H2 CHECKPOINT SYNC](https://h2database.com/html/commands.html#checkpoint): the SYN-004 probe verifies H2 2.5.250 on Java 25; the selected state store uses zero write delay plus an explicit sync before durable acknowledgment.

## Storage providers

- [WebDAV RFC 4918](https://www.rfc-editor.org/info/rfc4918/): DAV methods, multistatus and resource semantics.
- [Apache Commons Net FTPClient](https://commons.apache.org/proper/commons-net/apidocs/org/apache/commons/net/ftp/FTPClient.html): streaming FTP lifecycle and command completion.
- [Apache Commons Net FTPSClient](https://commons.apache.org/proper/commons-net/apidocs/org/apache/commons/net/ftp/FTPSClient.html): TLS setup and hostname-verification behavior.
- [Dropbox OAuth guide](https://developers.dropbox.com/oauth-guide): authorization, PKCE and token handling.
- [Dropbox detecting changes guide](https://developers.dropbox.com/detecting-changes-guide): cursors and longpoll.
- [Dropbox performance guide](https://developers.dropbox.com/dbx-performance-guide): rate limiting and write concurrency considerations.

Dependency versions and provider behavior must be revalidated during implementation. Milestone effort and benchmark targets are planning judgments, not claims from these sources.
