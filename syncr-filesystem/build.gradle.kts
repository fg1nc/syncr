plugins {
    id("syncr.library")
}

description = "Reading, watching and safely writing the files of a synchronized folder."

dependencies {
    api(project(":syncr-model"))
}
