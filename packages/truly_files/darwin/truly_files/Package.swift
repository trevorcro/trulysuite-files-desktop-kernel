// swift-tools-version: 5.9
// truly_files on the iPhone and the Mac (the user asked, 2026-11-12):
// folders the user opened, kept across launches (TrulyFilesFoldersPlugin).
import PackageDescription

let package = Package(
    name: "truly_files",
    platforms: [
        .iOS("15.0"),
        .macOS("12.0"),
    ],
    products: [
        .library(name: "truly-files", targets: ["truly_files"])
    ],
    dependencies: [],
    targets: [
        .target(
            name: "truly_files",
            dependencies: [],
            resources: [
                .process("PrivacyInfo.xcprivacy")
            ]
        )
    ]
)
