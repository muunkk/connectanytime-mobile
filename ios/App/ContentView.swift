import Accessibility
import NetworkExtension
import SwiftUI
import UserNotifications

struct ContentView: View {
    @EnvironmentObject private var vpn: VPNController
    @Environment(\.scenePhase) private var scenePhase
    @State private var password = ""
    @State private var starting = false
    @State private var newNetwork = ""
    @FocusState private var focused: Field?

    private enum Field { case netID, password, network, server }

    private var active: Bool { vpn.isConnected || vpn.isBusy }
    private var ready: Bool {
        !vpn.netID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            (vpn.hasPassword || !password.isEmpty)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    VStack(spacing: 16) {
                        Image(systemName: symbol)
                            .font(.system(size: 56, weight: .regular))
                            .foregroundStyle(vpn.isConnected ? Color.accentColor : .secondary)
                            .contentTransition(.symbolEffect(.replace))
                            .accessibilityHidden(true) // the status text says it
                        Text(statusText)
                            .font(.headline)
                        Button {
                            focused = nil
                            if active {
                                Task { await vpn.disconnect() }
                            } else {
                                savePassword(andConnect: true)
                            }
                        } label: {
                            Text(active ? "Disconnect" : starting ? "Connecting…" : "Connect")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.borderedProminent)
                        .controlSize(.large)
                        .tint(active ? .red : .accentColor)
                        .disabled(vpn.status == .disconnecting || (!active && (starting || !ready)))
                        if let error = vpn.lastError {
                            Text(error)
                                .font(.footnote)
                                .foregroundStyle(.red)
                                .multilineTextAlignment(.center)
                                .textSelection(.enabled)
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .padding(.vertical, 12)
                }

                if let loginAt = vpn.loginAt { SessionSection(loginAt: loginAt) }

                Section {
                    TextField("NetID", text: $vpn.netID)
                        .textContentType(.username)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .focused($focused, equals: .netID)
                        .submitLabel(.next)
                        .onSubmit { focused = .password }
                    HStack {
                        SecureField(vpn.hasPassword ? "Password saved" : "Password", text: $password)
                            .textContentType(.password)
                            .focused($focused, equals: .password)
                            .submitLabel(.done)
                            .onSubmit { savePassword() } // Return saves
                        Button("Save") { savePassword() }
                            .disabled(password.isEmpty || starting)
                    }
                } header: {
                    Text("NYU account")
                } footer: {
                    Text("Connect saves your password in Keychain. Approve Duo if asked.")
                }

                Section {
                    Toggle("Stay Connected", isOn: $vpn.stayConnected)
                } footer: {
                    if vpn.stayConnected {
                        Text("Rejoin your session on any network without another Duo prompt. Disconnect to stop.")
                    }
                }

                if !vpn.stayConnected {
                    Section {
                        ForEach(vpn.autoNetworks, id: \.self) { Text($0) }
                            .onDelete { vpn.removeAutoNetworks(at: $0) }
                        Button("Add Current Wi-Fi") {
                            Task {
                                if let ssid = await vpn.currentWiFi() {
                                    vpn.addAutoNetwork(ssid)
                                } else {
                                    focused = .network
                                }
                            }
                        }
                        HStack {
                            TextField("Wi-Fi name", text: $newNetwork)
                                .autocorrectionDisabled()
                                .textInputAutocapitalization(.never)
                                .focused($focused, equals: .network)
                                .onSubmit(addNetwork)
                            Button("Add", action: addNetwork)
                                .disabled(newNetwork.trimmingCharacters(in: .whitespaces).isEmpty)
                        }
                    } header: {
                        Text("Auto-connect")
                    } footer: {
                        Text("Rejoin an open session on these Wi-Fi networks. Disconnect to pause.")
                    }
                }

                Section {
                    TextField("Server", text: $vpn.server)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                        .keyboardType(.URL)
                        .focused($focused, equals: .server)
                } header: {
                    Text("Server")
                } footer: {
                    Text(AppConfig.buildDescription).textSelection(.enabled)
                }
            }
            .navigationTitle("ConnectAnytime")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                NavigationLink("Activity") { ActivityView() }
            }
        }
        .task { await vpn.load() }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { vpn.refresh() } // e.g. back from approving in Duo
        }
        .onChange(of: vpn.errors) { // so VoiceOver reads it out, even when it's the same again
            if let error = vpn.lastError { AccessibilityNotification.Announcement(error).post() }
        }
    }

    private func savePassword(andConnect: Bool = false) {
        guard !starting else { return }
        focused = nil
        if !password.isEmpty {
            let saved = vpn.savePassword(password)
            password = ""
            guard saved else { return } // Never fall back to the old password.
        } else if !andConnect {
            return
        }
        starting = andConnect
        Task {
            // Ask at setup, before approval can take the user away to Duo.
            _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])
            if andConnect {
                await vpn.connect()
                starting = false
            }
        }
    }

    private func addNetwork() {
        vpn.addAutoNetwork(newNetwork)
        newNetwork = ""
    }

    private var symbol: String {
        switch vpn.status {
        case .connected: "network"
        case .connecting, .reasserting, .disconnecting: "network.badge.shield.half.filled"
        default: "network.slash"
        }
    }

    private var statusText: String {
        switch vpn.status {
        case .connected: "Connected"
        // A rejoin from the saved session asks for no Duo, and the app can't tell which this is.
        case .connecting: "Connecting… approve Duo if asked"
        case .reasserting: "Reconnecting…"
        case .disconnecting: "Disconnecting…"
        default: "Not connected"
        }
    }
}

/// How long this session has lasted since the login, and the latest the server ends it.
/// Tapping the first row switches it to the time left; that choice is kept.
struct SessionSection: View {
    let loginAt: Date
    @AppStorage("sessionShowsRemaining") private var showsRemaining = false
    @Environment(\.scenePhase) private var scenePhase
    @State private var clockRevision = 0

    var body: some View {
        Section {
            let schedule = SessionDurationSchedule(loginAt: loginAt, showsRemaining: showsRemaining)
            TimelineView(schedule) { context in
                let elapsed = context.date.timeIntervalSince(loginAt)
                // Time left rounds up, so it reads 0:00:00 only at the limit.
                let shown = showsRemaining ? (SessionClock.limit - elapsed).rounded(.up) : elapsed
                let label = showsRemaining ? "Remaining" : "Duration"
                Button { showsRemaining.toggle() } label: {
                    LabeledContent(label) {
                        Text((showsRemaining && shown >= 1 ? "−" : "") + SessionClock.span(shown)).monospacedDigit()
                    }
                }
                .tint(.primary)
                .accessibilityLabel(label)
                .accessibilityValue(SessionClock.spoken(shown))
                .accessibilityHint(showsRemaining ? "Shows how long the session has lasted" : "Shows the time left")
            }
            .id(schedule)
            .id(scenePhase)
            .id(clockRevision)
            .onReceive(NotificationCenter.default.publisher(for: UIApplication.significantTimeChangeNotification)) { _ in
                clockRevision += 1
            }
            SessionEndRow(loginAt: loginAt)
        } header: {
            Text("Session")
        } footer: {
            Text("Up to 72 hours, or 3 hours with no traffic.")
        }
    }
}

private struct SessionEndRow: View {
    let loginAt: Date
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.calendar) private var calendar
    @Environment(\.timeZone) private var timeZone
    @Environment(\.locale) private var locale

    var body: some View {
        var calendar = calendar
        calendar.timeZone = timeZone
        let schedule = SessionEndSchedule(loginAt: loginAt, calendar: calendar)
        let timeStyle = Date.FormatStyle(date: .omitted, time: .shortened, locale: locale,
                                        calendar: calendar, timeZone: timeZone)
        return TimelineView(schedule) { context in
            LabeledContent("Ends") {
                switch SessionClock.end(loginAt: loginAt, now: context.date) {
                case .at(let date):
                    let day = SessionClock.day(of: date, now: context.date, calendar: calendar, locale: locale)
                    Text("\(day), \(date.formatted(timeStyle))")
                // Orange marks it; the text keeps full contrast.
                case .inMinutes(let minutes):
                    EndingSoon(text: "in \(minutes) min")
                        .accessibilityLabel("in \(minutes) \(minutes == 1 ? "minute" : "minutes")")
                case .soon:
                    EndingSoon(text: "soon")
                }
            }
            .monospacedDigit()
        }
        // Recompute the current tick and local midnights on resume or a calendar change.
        .id(schedule)
        .id(scenePhase)
    }
}

/// The last hour's look: an orange mark before primary-coloured text.
private struct EndingSoon: View {
    let text: String
    var body: some View {
        HStack(spacing: 4) {
            Image(systemName: "exclamationmark.circle.fill").foregroundStyle(.orange).accessibilityHidden(true)
            Text(text).fontWeight(.semibold).foregroundStyle(.primary)
        }
        .accessibilityElement(children: .combine)
    }
}

/// The tunnel's recent activity, newest first.
struct ActivityView: View {
    @State private var lines: [String] = []

    var body: some View {
        List(lines.reversed().indices, id: \.self) { index in
            Text(lines.reversed()[index])
                .font(.caption.monospaced())
                .textSelection(.enabled)
        }
        .overlay { if lines.isEmpty { ContentUnavailableView("No activity yet", systemImage: "list.bullet") } }
        .navigationTitle("Activity")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .topBarTrailing) {
                ShareLink(item: ([AppConfig.buildDescription] + lines).joined(separator: "\n")) {
                    Label("Share", systemImage: "square.and.arrow.up").labelStyle(.iconOnly) // named for VoiceOver
                }
                .disabled(lines.isEmpty)
                Button("Clear") {
                    ActivityLog.clear()
                    lines = []
                }
                .disabled(lines.isEmpty)
            }
        }
        .refreshable { lines = ActivityLog.read() }
        .onAppear { lines = ActivityLog.read() }
    }
}
