plugins {
    id("syncr.java-conventions")
}

dependencies {
    // AES-GCM and HMAC come from the JDK; Argon2id from Bouncy Castle (ADR-009).
    implementation(libs.bouncycastle.prov)
}
