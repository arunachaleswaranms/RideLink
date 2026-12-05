import Foundation

/// The `isExcludedFromBackup` attribute, behind a seam so a test can make applying it fail — the one
/// case `DeviceLocalDirectory` exists to handle and that no real APFS app container is known to
/// produce on demand.
public protocol BackupExclusionAttribute: Sendable {
    func isExcluded(_ url: URL) throws -> Bool
    func exclude(_ url: URL) throws
}

/// The real attribute: `URLResourceValues.isExcludedFromBackup`, read fresh every time (a `URL`
/// caches resource values, and the question is always what is on disk now).
public struct FileSystemBackupExclusion: BackupExclusionAttribute {
    public init() {}

    public func isExcluded(_ url: URL) throws -> Bool {
        try URL(fileURLWithPath: url.path).resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true
    }

    public func exclude(_ url: URL) throws {
        var target = URL(fileURLWithPath: url.path)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try target.setResourceValues(values)
    }
}

/// ARCHITECTURE §11 item 8 (SEC-006): nothing RideLink stores leaves the phone through the
/// platform's own backup or migration. iOS's half of the rule Android enforces with
/// `allowBackup="false"` and `dataExtractionRules`.
///
/// Everything the app writes to disk lives under three `Application Support/RideLink/` directories —
/// `security/` (`trusted_peers.json`, `peer_id`), `music/` (the library database and the imported
/// files) and `transfer_cache/` (verified peer transfers). `Application Support` is backed up by
/// default, so each of the three is created through here and marked `isExcludedFromBackup`, which
/// excludes the directory and everything beneath it. The identity key needs nothing: it is a
/// Keychain item with `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` and never migrates.
///
/// **The exclusion is mandatory, so a failure to apply it is never swallowed.** `prepare` throws;
/// `writeGuard` turns that into a check a writer runs before it puts new data in the directory,
/// reporting the failure and refusing the write. Each write re-applies the attribute, so a transient
/// failure is retried at the next write and a lost flag is restored. Applying it is idempotent and
/// changes nothing about the directory's contents or how the app reads them.
public enum DeviceLocalDirectory {
    /// Creates `directory` (and any missing parents) if needed, then excludes it from backup.
    /// Throws if either step fails, or if the attribute still does not read back as set.
    @discardableResult
    public static func prepare(
        _ directory: URL,
        attribute: any BackupExclusionAttribute = FileSystemBackupExclusion()
    ) throws -> URL {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        if try !attribute.isExcluded(directory) {
            try attribute.exclude(directory)
            guard try attribute.isExcluded(directory) else { throw BackupExclusionNotApplied() }
        }
        return directory
    }

    /// What a writer calls immediately before it adds data under `directory`: `prepare`, with any
    /// failure handed to `onFailure` (the app logs it) and then rethrown so the write does not
    /// happen. Nothing is cached — every call re-checks — which is what makes it a retry.
    public static func writeGuard(
        for directory: URL,
        attribute: any BackupExclusionAttribute = FileSystemBackupExclusion(),
        onFailure: @escaping @Sendable (any Error) -> Void
    ) -> @Sendable () throws -> Void {
        {
            do {
                try prepare(directory, attribute: attribute)
            } catch {
                onFailure(error)
                throw error
            }
        }
    }
}

extension DeviceLocalDirectory {
    /// A log-safe description of a preparation failure: the error's domain and code only, never its
    /// message, which for a file-system error carries the full container path (CLAUDE.md logging).
    public static func describe(_ error: any Error) -> String {
        if error is BackupExclusionNotApplied { return "attribute did not read back as set" }
        let nsError = error as NSError
        return "\(nsError.domain) \(nsError.code)"
    }
}

/// The attribute was set without error but does not read back as set.
public struct BackupExclusionNotApplied: Error, Equatable {
    public init() {}
}
