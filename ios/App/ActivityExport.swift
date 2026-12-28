import CoreTransferable

/// Keep the displayed snapshot even if the log is cleared or refreshed before export.
struct ActivityExport: Transferable {
    let lines: [String]

    static var transferRepresentation: some TransferRepresentation {
        ProxyRepresentation(exporting: { (item: ActivityExport) in
            ([AppConfig.buildDescription] + item.lines).joined(separator: "\n")
        })
    }
}
