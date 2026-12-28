// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "SyncrMenuBar",
    platforms: [.macOS(.v13)],
    targets: [
        .executableTarget(name: "SyncrMenuBar", path: "Sources/SyncrMenuBar")
    ]
)
