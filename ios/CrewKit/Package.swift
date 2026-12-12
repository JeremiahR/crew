// swift-tools-version: 5.9
import PackageDescription

// CrewKit speaks crewd's protocol (docs/protocol.md): no UIKit in it, so it
// builds and is tested on Linux as well as on Apple's systems. CrewSSH is
// the ssh transport the iPhone app connects with.
let package = Package(
    name: "CrewKit",
    platforms: [.iOS(.v17), .macOS(.v14)],
    products: [
        .library(name: "CrewKit", targets: ["CrewKit"]),
        .library(name: "CrewSSH", targets: ["CrewSSH"]),
    ],
    dependencies: [
        .package(url: "https://github.com/apple/swift-nio.git", from: "2.65.0"),
        .package(url: "https://github.com/apple/swift-nio-ssh.git", from: "0.9.0"),
        .package(url: "https://github.com/apple/swift-crypto.git", "3.0.0"..<"5.0.0"),
    ],
    targets: [
        .target(name: "CrewKit"),
        .target(
            name: "CrewSSH",
            dependencies: [
                "CrewKit",
                .product(name: "NIOCore", package: "swift-nio"),
                .product(name: "NIOPosix", package: "swift-nio"),
                .product(name: "NIOSSH", package: "swift-nio-ssh"),
                .product(name: "Crypto", package: "swift-crypto"),
            ]
        ),
        .testTarget(
            name: "CrewKitTests",
            dependencies: [
                "CrewKit",
                "CrewSSH",
                .product(name: "NIOSSH", package: "swift-nio-ssh"),
                .product(name: "Crypto", package: "swift-crypto"),
            ]
        ),
    ]
)
