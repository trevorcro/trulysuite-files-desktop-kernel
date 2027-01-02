// Folders the user opened in Truly Suite Files on the iPhone and in the Mac
// App Store build (the user asked, 2026-11-12). Both let an app into a
// folder only once the user picks it; a bookmark made then lets the app
// back in at the next launch. Dart side: opened_folders.dart, channel
// "trulysuite/files_folders":
//   bookmark {path}     -> the folder's bookmark (base64), or nil
//   open {bookmark}     -> {path, stale}, the folder entered, or nil
//   close {path}        -> lets go of a folder entered
#if os(iOS)
import Flutter
#else
import FlutterMacOS
#endif
import Foundation

public class TrulyFilesFoldersPlugin: NSObject, FlutterPlugin {
    /// The folders entered, by path, until closed or the app ends.
    private var entered: [String: URL] = [:]

    public static func register(with registrar: FlutterPluginRegistrar) {
        #if os(iOS)
        let messenger = registrar.messenger()
        #else
        let messenger = registrar.messenger
        #endif
        let channel = FlutterMethodChannel(
            name: "trulysuite/files_folders", binaryMessenger: messenger)
        registrar.addMethodCallDelegate(TrulyFilesFoldersPlugin(), channel: channel)
    }

    // The Mac's sandbox needs a security-scoped bookmark; the iPhone's
    // bookmark of a picked folder carries its access as it is.
    #if os(macOS)
    private static let makeOptions: URL.BookmarkCreationOptions = [.withSecurityScope]
    private static let readOptions: URL.BookmarkResolutionOptions = [.withSecurityScope]
    #else
    private static let makeOptions: URL.BookmarkCreationOptions = []
    private static let readOptions: URL.BookmarkResolutionOptions = []
    #endif

    public func handle(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let args = call.arguments as? [String: Any] ?? [:]
        switch call.method {
        case "bookmark":
            guard let path = args["path"] as? String else { return result(nil) }
            let url = URL(fileURLWithPath: path, isDirectory: true)
            let entering = url.startAccessingSecurityScopedResource()
            defer { if entering { url.stopAccessingSecurityScopedResource() } }
            do {
                let data = try url.bookmarkData(
                    options: Self.makeOptions,
                    includingResourceValuesForKeys: nil,
                    relativeTo: nil)
                result(data.base64EncodedString())
            } catch {
                NSLog("truly_files: bookmark %@: %@", path, error.localizedDescription)
                result(nil)
            }
        case "open":
            guard let text = args["bookmark"] as? String,
                  let data = Data(base64Encoded: text) else { return result(nil) }
            var stale = false
            do {
                let url = try URL(
                    resolvingBookmarkData: data,
                    options: Self.readOptions,
                    relativeTo: nil,
                    bookmarkDataIsStale: &stale)
                if entered[url.path] == nil {
                    if url.startAccessingSecurityScopedResource() {
                        entered[url.path] = url
                    }
                }
                result(["path": url.path, "stale": stale])
            } catch {
                NSLog("truly_files: open a kept folder: %@", error.localizedDescription)
                result(nil)
            }
        case "close":
            if let path = args["path"] as? String, let url = entered.removeValue(forKey: path) {
                url.stopAccessingSecurityScopedResource()
            }
            result(nil)
        default:
            result(FlutterMethodNotImplemented)
        }
    }
}
