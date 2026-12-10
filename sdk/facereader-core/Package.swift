// swift-tools-version:5.9
// The FaceReader interface and its stand-in for the iOS SDK (red zone: ML lead and security lead).
import PackageDescription

let package = Package(
    name: "FaceReader",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [
        .library(name: "FaceReaderAPI", targets: ["FaceReaderAPI"]),
        .library(name: "MockFaceReader", targets: ["MockFaceReader"]),
    ],
    targets: [
        .target(name: "FaceReaderAPI", path: "api/swift/FaceReaderAPI"),
        .target(name: "MockFaceReader", dependencies: ["FaceReaderAPI"], path: "mock/swift/MockFaceReader"),
        .testTarget(name: "MockFaceReaderTests", dependencies: ["MockFaceReader"], path: "mock/swift/Tests/MockFaceReaderTests"),
    ]
)
