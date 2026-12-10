// swift-tools-version:5.9
// The FacePal iOS SDK (stage P, ADR-0020). FacePalCore holds every rule and builds on Linux too
// (swift-crypto), so CI tests it without a Mac; FacePal adds the Secure Enclave, App Attest,
// pinning, Universal Links and screens, on iOS only.
import PackageDescription

let package = Package(
    name: "FacePal",
    defaultLocalization: "en",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [
        .library(name: "FacePal", targets: ["FacePal"]),
        .library(name: "FacePalCore", targets: ["FacePalCore"]),
    ],
    dependencies: [
        .package(path: "../facereader-core"),
        .package(url: "https://github.com/apple/swift-crypto.git", "3.9.0"..<"4.0.0"),
    ],
    targets: [
        .target(
            name: "FacePalCore",
            dependencies: [
                .product(name: "FaceReaderAPI", package: "facereader-core"),
                .product(name: "Crypto", package: "swift-crypto"),
            ]
        ),
        .target(
            name: "FacePal",
            dependencies: ["FacePalCore", .product(name: "MockFaceReader", package: "facereader-core")],
            resources: [.process("Resources")]
        ),
        .testTarget(
            name: "FacePalCoreTests",
            dependencies: ["FacePalCore", .product(name: "MockFaceReader", package: "facereader-core")]
        ),
    ]
)
