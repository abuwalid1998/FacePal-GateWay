// swift-tools-version:5.9
// The FaceReader for iOS (red zone: ML lead and security lead): the interface, its stand-in, and
// the real reader, which is the C++ core compiled from the same sources as Android's (ADR-0022).
import PackageDescription

let package = Package(
    name: "FaceReader",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [
        .library(name: "FaceReaderAPI", targets: ["FaceReaderAPI"]),
        .library(name: "MockFaceReader", targets: ["MockFaceReader"]),
        .library(name: "FaceReaderNative", targets: ["FaceReaderNative"]),
    ],
    targets: [
        .target(name: "FaceReaderAPI", path: "api/swift/FaceReaderAPI"),
        .target(name: "MockFaceReader", dependencies: ["FaceReaderAPI"], path: "mock/swift/MockFaceReader"),
        .testTarget(name: "MockFaceReaderTests", dependencies: ["MockFaceReader"], path: "mock/swift/Tests/MockFaceReaderTests"),
        .target(
            name: "FaceReaderCore",
            path: "core",
            exclude: ["tests", "CMakeLists.txt"],
            sources: ["src"],
            publicHeadersPath: "include",
            cxxSettings: [.headerSearchPath("src")]
        ),
        .target(name: "FaceReaderNative", dependencies: ["FaceReaderAPI", "FaceReaderCore"], path: "bindings/swift/FaceReaderNative"),
        .testTarget(name: "FaceReaderNativeTests", dependencies: ["FaceReaderNative"], path: "bindings/swift/Tests/FaceReaderNativeTests"),
    ],
    cxxLanguageStandard: .cxx17
)
