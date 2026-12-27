import SwiftUI

struct AdminAutoTraderView: View {
    let accessToken: String
    @ObservedObject private var session = AuthSessionCoordinator.shared
    @Environment(\.scenePhase) private var scenePhase
    @State private var visible = false
    @State private var snapshot: AdminOperationsSnapshot?
    @State private var error: String?
    @State private var syncing = false
    @State private var verifying = false
    @State private var readingOrders = false
    @State private var brokerNotice: String?
    @State private var history = [String]()
    @State private var catalog: String?
    @State private var evidence = [String]()
    @State private var checks = [String]()
    @State private var pendingCount: Int?
    @State private var recent: [BrokerOperationsEvent] = []
    var body: some View {
        TimelineView(.periodic(from: .now, by: 5)) { timeline in
            List {
                Section("Auto Trader · Observe only") {
                    LabeledContent("Execution", value: "LOCKED")
                    LabeledContent("New Risk", value: "DISABLED")
                    if let s = snapshot {
                        if s.trading_enabled { Text("Safety conflict: server reports trading enabled. No execution controls are available here.").foregroundStyle(.red) }
                        let healthy = s.accounts.filter { ["LIVE", "OBSERVING", "FRESH"].contains(AdminNavigationPresentation.status($0, snapshot: s.generated_at, now: timeline.date)) }.count
                        LabeledContent("Account health", value: "\(healthy) current · \(s.accounts.count - healthy) attention")
                        LabeledContent("Positions", value: "\(s.accounts.flatMap { AdminNavigationPresentation.openHoldings($0) }.count)")
                        Text("Updated \(AdminNavigationPresentation.time(s.generated_at))").font(.caption)
                        if !OperationsPresentation.currentSnapshot(s.generated_at, now: timeline.date) { Text("Display stale — refresh required").foregroundStyle(.orange) }
                    }
                    NavigationLink("Safety details · Execution remains disabled") {
                        List {
                            Text("This console reads stored broker observations. It does not place orders or authorize new risk.")
                            Text("Unknown protection, stale evidence and unqualified market data remain limitations. Model evidence does not authorize trading.")
                        }.navigationTitle("Safety")
                    }
                }
                Section("Kraken · Read only") {
                    Button(syncing ? "Checking accounts…" : "Sync active accounts") {
                        Task { await refreshBroker() }
                    }.disabled(syncing || verifying || readingOrders)
                    Button(verifying ? "Verifying…" : "Verify identity and live balances") {
                        Task { await verify() }
                    }.disabled(verifying || syncing || readingOrders)
                    Button(readingOrders ? "Reading orders…" : "Read open orders and history") { Task { await readHistory() } }
                        .disabled(verifying || syncing || readingOrders)
                    if let brokerNotice { Text(brokerNotice).font(.caption).foregroundStyle(.orange) }
                    if let catalog { Text(catalog).font(.caption) }
                    ForEach(evidence.indices, id: \.self) { index in
                        let parts = evidence[index].split(separator: "\n", maxSplits: 1)
                        if parts.count == 2 {
                            DisclosureGroup(String(parts[0])) {
                                Text(String(parts[1])).font(.caption).fixedSize(horizontal: false, vertical: true)
                            }.privacySensitive()
                        } else {
                            Text(evidence[index]).font(.caption).privacySensitive()
                        }
                    }
                    if !history.isEmpty {
                        DisclosureGroup("Latest order results") {
                            Text(history.joined(separator: "\n")).font(.caption).fixedSize(horizontal: false, vertical: true)
                        }.privacySensitive()
                    }
                    if !checks.isEmpty { Text(checks.joined(separator: "\n\n")).font(.caption).privacySensitive() }
                }
                if let error { Section { Text(error).foregroundStyle(.orange) } }
                Section("Owner actions") { NavigationLink(pendingCount.map { "\($0) Pending Actions" } ?? "Pending Actions · Check status") { AdminPendingActionsView() } }
                if let s = snapshot {
                    Section("Broker accounts") {
                        ForEach(["ibkr", "kraken", "match_trader", "aqua", "aqua_funded"], id: \.self) { provider in
                            let rows = s.accounts.filter { $0.provider == provider && (provider != "kraken" || $0.binding_verified) && $0.active != false && $0.visible != false && !WorkspaceAccountPolicy.retired($0.connection_status) && !WorkspaceAccountPolicy.retired($0.status) }
                            if !rows.isEmpty {
                                NavigationLink { AdminAccountListView(accounts: rows, generated: s.generated_at, title: provider.uppercased()) } label: {
                                    VStack(alignment: .leading, spacing: 3) {
                                        Text(provider.uppercased()).font(.headline)
                                        Text("\(rows.count) accounts · \(rows.flatMap { AdminNavigationPresentation.openHoldings($0) }.count) positions").font(.caption)
                                    }
                                }
                            }
                        }
                        NavigationLink("All brokers & connection management") { AdminBrokerCenterView(accessToken: accessToken) }
                    }
                    Section("Watching now") {
                        if s.feed.available == false { Text(s.feed.note).font(.caption).foregroundStyle(.orange) }
                        LabeledContent("Last recorded decision", value: s.last_decision.map { AdminNavigationPresentation.time($0) } ?? "Unavailable")
                        let enabled = s.watch.filter(\.enabled)
                        let active = enabled.filter { ["LIVE", "FRESH", "SUCCESS", "OBSERVING"].contains(OperationsPresentation.permittedStatus($0.status, snapshotTime: s.generated_at, now: timeline.date)) }
                        LabeledContent("Active", value: "\(active.count)")
                        LabeledContent("Selected / awaiting evidence", value: "\(enabled.count - active.count)")
                        LabeledContent("Issues", value: "\(enabled.filter { $0.failure_category != nil }.count)")
                        LabeledContent("Disabled", value: "\(s.watch.count - enabled.count)")
                        if active.isEmpty { Text("No markets currently verified as being observed").font(.caption) }
                        NavigationLink("View all markets") { AdminMarketListView(snapshot: s) }
                    }
                }
                Section("Recent activity") {
                    ForEach(recent.prefix(3)) { e in
                        VStack(alignment: .leading, spacing: 3) {
                            Text(snapshot?.accounts.first { $0.canonical_account == e.account || $0.native_account == e.account }.map(AdminNavigationPresentation.account) ?? e.broker.uppercased()).font(.subheadline.bold())
                            Text("\(e.event_type.replacingOccurrences(of: "_", with: " ").capitalized) · \(e.freshness)").font(.caption)
                            Text(AdminNavigationPresentation.time(e.observed_at)).font(.caption).foregroundStyle(.secondary)
                        }
                    }
                    NavigationLink("Recent broker activity") { AdminBrokerActivityView(accessToken: accessToken) }
                    NavigationLink("Selected Trade Viewer") { ScrollView { AdminTraderCockpit(accessToken: accessToken).padding() }.navigationTitle("Trade Viewer") }
                    NavigationLink("Trade Intelligence") { TradeIntelligenceCenterView(accessToken: accessToken) }
                }
                Section("Observation") {
                    NavigationLink("Configure observations") {
                        AdvancedAdminOperationsView(accessToken: accessToken, preferencesOnly: true)
                    }
                    if BrokerRoomAccessPolicy.permits(session.capabilityProfile),
                       EpisodeReplayAccess.permits(session.capabilityProfile) {
                        NavigationLink("Select monitoring account") {
                            OwnerRegistryView(accessToken: accessToken, generation: session.sessionGeneration)
                        }
                        Text("Review retained evidence and OES Scanner picks. Selection never starts monitoring.").font(.caption)
                    }
                }
                Section("Advanced") { NavigationLink("Evidence, source coverage & watch preferences") { AdvancedAdminOperationsView(accessToken: accessToken) } }
            }.navigationTitle("Auto Trader").appInlineNavigationTitle()
                .onAppear { visible = true }.onDisappear { visible = false }
                .task(id: scenePhase) {
                    guard scenePhase == .active else { return }
                    async let initial: Void = load()
                    async let market: Void = loadCatalog()
                    #if DEBUG
                    let audit = ProcessInfo.processInfo.arguments.contains("--verify-kraken-reads")
                    if audit, !Task.isCancelled, scenePhase == .active { await readHistory() }
                    let readOnly = audit && ProcessInfo.processInfo.arguments.contains("--observations-only")
                    #else
                    let readOnly = false
                    #endif
                    if !Task.isCancelled, ProcessInfo.processInfo.systemUptime >= Self.nextCheck[AuthSessionCoordinator.shared.sessionGeneration,default: 0] { await verify() }
                    if !Task.isCancelled, !readOnly { await refreshBroker() }
                    await initial
                    await market
                    while !Task.isCancelled {
                        do { try await Task.sleep(for: .seconds(30)) } catch { return }
                        if visible { await load() }
                    }
                }.refreshable { await refreshBroker() }
        }
    }
    @MainActor private static var nextHistory: [UInt64:TimeInterval] = [:]
    @MainActor private func readHistory() async {
        let session = AuthSessionCoordinator.shared
        let generation = session.sessionGeneration
        guard !readingOrders, !verifying, !syncing, session.capabilityProfile?.isAdmin == true, session.capabilityProfile?.isBanned == false else { return }
        let now = ProcessInfo.processInfo.systemUptime
        guard now >= Self.nextHistory[generation,default: 0] else {
            brokerNotice = "Wait two minutes between order reads."
            return
        }
        Self.nextHistory = [generation:now + 120]
        readingOrders = true
        brokerNotice = nil
        defer { readingOrders = false }
        history = []
        do {
            let token = try await session.validAccessToken()
            let records = try await APIService.shared.fetchKrakenConnections(accessToken: token).connections
            for link in records where link.selectable && link.bindingVerified == true {
                guard session.isCurrentSession(generation), !Task.isCancelled else { return }
                let result = try? await APIService.shared.readKrakenOrders(link, generation: generation)
                guard session.isCurrentSession(generation), !Task.isCancelled else { return }
                guard let result else { history.append(link.connectionName + " · Order read unavailable"); continue }
                #if DEBUG
                let complete = ["working","closed","fills"].filter { ["RETURNED","FIRST_PAGE"].contains(result.sections[$0] ?? "") }
                print("[Navigation] count=97 included=\(complete.count) priced=\(result.records.filter { $0.section == "working" }.count) excluded=\(result.records.filter { $0.section == "closed" }.count) unpriced=\(result.records.filter { $0.section == "fills" }.count) elapsedMs=\((ProcessInfo.processInfo.systemUptime-now)*1000)")
                fflush(nil)
                #endif
                history.append(link.connectionName + " · " + result.received_at)
                for key in ["working","closed","fills"] {
                    let status = result.sections[key] ?? "Unavailable"
                    let rows = result.records.filter { $0.section == key }
                    history.append(key.capitalized + " · " + (["RETURNED","FIRST_PAGE"].contains(status) ? String(rows.count) + (status == "FIRST_PAGE" ? " on first page" : "") : status))
                    for row in rows.prefix(5) { history.append("\(row.symbol) · \(row.side) · \(row.status) · \(row.quantity ?? "—")") }
                }
            }
            guard session.isCurrentSession(generation), !Task.isCancelled else { return }
            if history.isEmpty { history = ["No verified active Kraken connections."] }
        } catch { if session.isCurrentSession(generation) { history = ["Order history unavailable."] } }
    }
    @MainActor private static var nextCheck: [UInt64:TimeInterval] = [:]
    @MainActor private func verify() async {
        let session = AuthSessionCoordinator.shared
        let generation = session.sessionGeneration
        guard !readingOrders, !verifying, !syncing, scenePhase == .active,
              session.capabilityProfile?.isAdmin == true, session.capabilityProfile?.isBanned == false else { return }
        let now = ProcessInfo.processInfo.systemUptime
        guard now >= Self.nextCheck[generation,default: 0] else {
            brokerNotice = "Wait two minutes between Kraken identity checks."
            return
        }
        Self.nextCheck = [generation:now+120]
        verifying = true
        brokerNotice = nil
        defer { verifying = false }
        do {
            let token = try await session.validAccessToken()
            guard session.isCurrentSession(generation) else { return }
            let api = APIService.shared
            let records = try await api.fetchKrakenConnections(accessToken: token).connections.filter(\.reviewable)
            guard session.isCurrentSession(generation), !Task.isCancelled else { return }
            let results = try await api.checkSavedKrakenLinks(records, token: token, generation: generation)
            guard session.isCurrentSession(generation), !Task.isCancelled else { return }
            evidence = records.map { ($0.displayName ?? $0.connectionName) + " · " + (results[$0.id] ?? "Unverified") }
            if records.isEmpty { evidence = ["No active Kraken connections."] }
            if checks.isEmpty {
                checks = records.filter(\.selectable).map { ($0.displayName ?? $0.connectionName) + " · Last saved sync " + ($0.lastSyncAt ?? "unavailable") }
            }
        } catch {
            if session.isCurrentSession(generation) { evidence = ["Live verification unavailable. Check account access and retry in two minutes."] }
        }
    }
    @MainActor private func loadCatalog() async {
        let now = ProcessInfo.processInfo.systemUptime
        let session = AuthSessionCoordinator.shared
        let generation = session.sessionGeneration
        let api = APIService.shared
        if let token = try? await session.validAccessToken(), session.isCurrentSession(generation),
           session.capabilityProfile?.isAdmin == true, session.capabilityProfile?.isBanned == false {
            if let pairs = try? await api.fetchKrakenInstruments(accessToken: token), pairs.success, pairs.provider.lowercased() == "kraken", session.isCurrentSession(generation) {
                #if DEBUG
                print("[Navigation] count=98 included=\(pairs.instruments.count) elapsedMs=\((ProcessInfo.processInfo.systemUptime-now)*1000)")
                fflush(nil)
                #endif
                catalog = "Kraken · \(pairs.instruments.count) instruments · \(pairs.freshness)"
            }
        }
    }
    @MainActor private func refreshBroker() async {
        guard !readingOrders, !syncing, !verifying, scenePhase == .active else { return }
        let session = AuthSessionCoordinator.shared
        let generation = session.sessionGeneration
        guard session.capabilityProfile?.isAdmin == true, session.capabilityProfile?.isBanned == false else { return }
        syncing = true
        brokerNotice = nil
        checks = []
        defer { syncing = false }
        do {
            let token = try await session.validAccessToken()
            guard session.isCurrentSession(generation) else { return }
            let records = try await APIService.shared.fetchKrakenConnections(accessToken: token).connections.filter(\.selectable)
            guard session.isCurrentSession(generation), !Task.isCancelled else { return }
            if records.isEmpty { checks = ["No active Kraken connections. Check broker management."] }
            for link in records {
                guard session.isCurrentSession(generation), !Task.isCancelled else { return }
                let label = link.displayName ?? link.connectionName
                do {
                    let result = try await APIService.shared.syncKrakenConnection(connectionId: link.connectionId, accessToken: token)
                    checks.append(label + " · Last successful read " + (result.brokerTruth?.observed_at ?? "unavailable"))
                } catch {
                    guard session.isCurrentSession(generation), !Task.isCancelled else { return }
                    checks.append(label + " · Last successful sync " + (link.lastSyncAt ?? "unavailable") + " · " + KrakenRecovery.message(error))
                }
            }
            guard session.isCurrentSession(generation), !Task.isCancelled else { return }
            if !records.isEmpty { await load() }
        } catch { if session.isCurrentSession(generation) { errorMessage() } }
    }
    private func errorMessage() { brokerNotice = "Account refresh unavailable. Check the connection and retry." }
    private func load() async {
        do {
            snapshot = try await APIService.shared.fetchAdminOperations(accessToken: accessToken)
            pendingCount = try? await APIService.shared.pendingIBKRClaims().requests.count
            recent = (try? await APIService.shared.fetchBrokerOperationsEvidence(accessToken: accessToken, cursor: nil).events) ?? []
            error = nil
        }
        catch {
            snapshot = nil
            self.error = "Watch settings and decisions unavailable. Retry with pull to refresh. Kraken reads are listed separately."
        }
    }
}

struct AdminBrokerCenterView: View {
    let accessToken: String
    @State private var snapshot: AdminOperationsSnapshot?
    @State private var error: String?
    var body: some View {
        List {
            Section { NavigationLink("Pending Actions · Review enrollments") { AdminPendingActionsView() } }
            if let error { Text(error).foregroundStyle(.orange) }
            Section("Connections") {
                if let s = snapshot {
                    ForEach(["personal", "business"], id: \.self) { ownership in
                        let accounts = s.accounts.filter { $0.provider == "ibkr" && $0.ownership.lowercased() == ownership }
                        NavigationLink { AdminAccountListView(accounts: accounts, generated: s.generated_at, title: "IBKR " + ownership.capitalized) } label: {
                            VStack(alignment: .leading) {
                                Text("IBKR " + ownership.capitalized).font(.headline)
                                Text(accounts.isEmpty ? "No qualified observation" : accounts.map { "…\(($0.native_account ?? "Unknown").suffix(4)) · \(AdminNavigationPresentation.status($0, snapshot: s.generated_at))" }.joined(separator: " / ")).font(.caption)
                            }
                        }
                    }
                    NavigationLink("Kraken") { AdminAccountListView(accounts: s.accounts.filter { $0.provider == "kraken" }, generated: s.generated_at, title: "Kraken") }
                    NavigationLink("Aqua / Match-Trader") {
                        List {
                            ForEach(s.accounts.filter { ["aqua", "match_trader", "aqua_funded"].contains($0.provider) }) { a in
                                NavigationLink { AdminAccountDetailView(account: a, generated: s.generated_at) } label: { AdminAccountRow(account: a, generated: s.generated_at) }
                            }
                            AquaConnectionLink(title: "Official API connection · Manage securely")
                            Text("No listed account means current observation is not established. API intake and live observation are separate.").font(.caption)
                        }.navigationTitle("Aqua / Match-Trader")
                    }
                } else { Text("Broker status unavailable") }
            }
        }.navigationTitle("Brokers").task { await load() }.refreshable { await load() }
    }
    private func load() async {
        do { snapshot = try await APIService.shared.fetchAdminOperations(accessToken: accessToken); error = nil }
        catch { snapshot = nil; self.error = "Broker summaries unavailable or access denied." }
    }
}

struct AdminAccountListView: View {
    let accounts: [OperationsAccount]
    let generated: String
    let title: String
    var body: some View {
        List {
            if accounts.isEmpty { Text("No qualified account observation available") }
            ForEach(accounts) { a in
                NavigationLink { AdminAccountDetailView(account: a, generated: generated) } label: { AdminAccountRow(account: a, generated: generated) }
            }
        }.navigationTitle(title)
    }
}

struct AdminAccountRow: View {
    let account: OperationsAccount
    let generated: String
    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(AdminNavigationPresentation.account(account)).font(.headline)
            Text("\(AdminNavigationPresentation.status(account, snapshot: generated)) · \(AdminNavigationPresentation.positionCount(account, snapshot: generated))").font(.caption)
            Text("Equity \(AdminNavigationPresentation.money(account.metrics.first { ["equity", "net_liquidation"].contains($0.name.lowercased()) }?.value, currency: account.currency))").font(.subheadline)
            Text(AdminNavigationPresentation.time(account.observed_at ?? account.last_sync)).font(.caption).foregroundStyle(.secondary)
            Text(AdminNavigationPresentation.observationSummary(account, snapshot: generated)).font(.caption).foregroundStyle(.secondary)
        }.padding(.vertical, 4)
    }
}

struct AdminAccountDetailView: View {
    let account: OperationsAccount
    let generated: String
    var body: some View {
        List {
            Section("Account summary") {
                Text(AdminNavigationPresentation.status(account, snapshot: generated)).font(.headline)
                ForEach(account.metrics) { metric in
                    LabeledContent(metric.name.replacingOccurrences(of: "_", with: " ").capitalized, value: AdminNavigationPresentation.money(metric.value, currency: account.currency))
                }
                Text("Protection: \(account.protection)").foregroundStyle(.orange)
                Text("Observation: \(AdminNavigationPresentation.time(account.observed_at ?? account.last_sync))").font(.caption)
            }
            Section("Positions") {
                ForEach(AdminNavigationPresentation.openHoldings(account)) { h in
                    NavigationLink {
                        List {
                            Text("Protection: \(h.protection)")
                            LabeledContent("Quantity", value: AdminNavigationPresentation.quantity(h.quantity))
                            LabeledContent("Average entry", value: AdminNavigationPresentation.money(h.average_cost, currency: h.currency ?? account.currency))
                            LabeledContent("Observed mark", value: AdminNavigationPresentation.money(h.provider_mark, currency: h.currency ?? account.currency))
                            DisclosureGroup("Advanced evidence") {
                                Text("Contract: \(h.conid ?? "UNKNOWN")")
                                Text("Native account: \(h.native_account ?? "UNKNOWN")")
                                Text("Provider time: \(h.provider_at ?? "UNKNOWN")")
                                Text("Receipt: \(h.received_at ?? "UNKNOWN")")
                                Text("Evidence: \(h.state)")
                            }
                        }.navigationTitle(h.symbol)
                    } label: {
                        VStack(alignment: .leading, spacing: 3) {
                            Text("\(h.symbol) · \(AdminNavigationPresentation.quantity(h.quantity)) \(h.side ?? "")").font(.headline)
                            Text("Open P/L \(AdminNavigationPresentation.money(h.unrealized_pnl, currency: h.currency ?? account.currency))").font(.subheadline)
                            Text("Protection: \(h.protection)").font(.caption).foregroundStyle(.orange)
                        }
                    }
                }
            }
            Section("Advanced evidence") {
                DisclosureGroup("Identity, freshness & limitations") {
                    Text("\(account.label) · \(account.ownership)")
                    Text("Native: \(account.native_account ?? "UNKNOWN")")
                    Text("Canonical: \(account.canonical_account ?? "UNKNOWN")")
                    Text("Connection suffix: \(account.connection_suffix)")
                    Text("Provider: \(account.provider_at ?? "UNKNOWN") · Receipt: \(account.received_at ?? "UNKNOWN")")
                    Text("Orders: \(account.orders_status) · Executions: \(account.executions_status ?? "UNKNOWN")")
                    Text("Market data: \(account.qualification ?? "UNKNOWN")")
                    Text(account.reason)
                    ForEach(account.asset_balances + account.risk) { m in Text("\(m.name): \(m.formatted) · \(m.state)") }
                }
            }
        }.navigationTitle(AdminNavigationPresentation.account(account)).appInlineNavigationTitle()
    }
}

private struct AdminMarketListView: View {
    let snapshot: AdminOperationsSnapshot
    @State private var filter = "Active"
    var rows: [OperationsWatch] {
        snapshot.watch.filter { row in
            if filter == "All" { return true }
            let current = OperationsPresentation.permittedStatus(row.status, snapshotTime: snapshot.generated_at)
            let active = row.enabled && ["LIVE", "FRESH", "SUCCESS", "OBSERVING"].contains(current)
            return filter == "Active" ? active : row.enabled && !active
        }
    }
    var body: some View {
        List {
            Picker("Markets", selection: $filter) { ForEach(["Active", "Attention", "All"], id: \.self) { Text($0) } }.pickerStyle(.segmented)
            if rows.isEmpty { Text("No markets in this category") }
            ForEach(rows) { row in
                DisclosureGroup(row.label) {
                    Text(row.enabled ? OperationsPresentation.permittedStatus(row.status, snapshotTime: snapshot.generated_at) : "Disabled")
                    Text(AdminNavigationPresentation.time(row.observed_at))
                    Text(row.reason).font(.caption)
                }
            }
        }.navigationTitle("Markets")
    }
}
