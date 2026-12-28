plugins {
    id("syncr.library")
}

description = "The encryption of syncr repositories: keys, sealed objects and fixed-size framing."

dependencies {
    // AES-GCM and HMAC come from the JDK; Argon2id from Bouncy Castle (ADR-009).
    implementation(libs.bouncycastle.prov)
}
