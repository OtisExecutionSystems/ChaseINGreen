import SwiftUI

@MainActor final class DiscoverFeed: ObservableObject {
    private(set) var snapshots = [DiscoverSource: MovementSnapshot]()
    @Published private(set) var retries = [DiscoverSource: Date]()
    @Published private(set) var failed = Set<DiscoverSource>()
    @Published private(set) var source: DiscoverSource?
    @Published var search = ""
    @Published var order = DiscoverOrder.movement
    var catalogs: [MovementSnapshot] {
        if let source { return [snapshots[source]].compactMap { $0 } }
        return DiscoverSource.providers.compactMap { snapshots[$0] }
    }
    // Retain an index of immutable references only. A snapshot change
    // invalidates both its own index and All before the next native draw.
    private var warm = [DiscoverSource?: [DiscoverStrip]]()
    private var preparations = [DiscoverSource?: Task<Void, Never>]()
    private func clearIndexes() {
        preparations.values.forEach { $0.cancel() }
        preparations.removeAll()
        warm.removeAll()
    }

    private func reindex(_ provider: DiscoverSource) {
        for key in [Optional(provider), nil] {
            preparations[key]?.cancel()
            warm[key] = nil
            let inputs = (key.map { [$0] } ?? DiscoverSource.providers).compactMap { snapshots[$0] }
            guard !inputs.isEmpty else { continue }
            preparations[key] = Task { [weak self] in
                guard !Task.isCancelled else { return }
                let sorted = await Task.detached(priority: .utility) {
                    DiscoverStrip.groups(inputs, query: "", order: .movement, direction: "Both")
                }.value
                guard !Task.isCancelled else { return }
                self?.warm[key] = sorted
                self?.preparations[key] = nil
            }
        }
    }

    func groups(_ batches: [MovementSnapshot], order: DiscoverOrder) -> [DiscoverStrip] {
        guard !batches.isEmpty else { return [] }
        if search.isEmpty, order == .movement, let ready = warm[source] {
            switch direction {
            case "Long": return ready.filter { $0.kind == 0 || $0.kind == 4 }
            case "Short": return ready.filter { $0.kind == 2 || $0.kind == 4 }
            default: return ready
            }
        }
        return DiscoverStrip.groups(batches, query: search, order: order, direction: direction)
    }

    @Published private(set) var direction = "Both"
    // Interrupt only idle waits. Never cancel or duplicate a broker read on selection.
    private var idle = [DiscoverSource: Task<Void, Never>]()
    var visible = false {
        didSet { if visible && !oldValue, let source { idle[source]?.cancel() } }
    }
    private(set) var owner: UInt64?
    private var denied = false
    func clear() {
        clearIndexes()
        snapshots.removeAll()
        retries.removeAll()
        failed.removeAll()
        source = nil
        search = ""
        order = .movement
        direction = "Both"
        denied = false
        owner = nil
    }
    #if DEBUG
    var requestStart: Double?
    var started: (String, Double)?
    #endif
    func measure(_ action: String) {
        #if DEBUG
        started = (action, ProcessInfo.processInfo.systemUptime)
        #endif
    }
    func chooseDirection(_ value: String) {
        measure("direction")
        direction = value
    }
    func select(_ value: DiscoverSource?) {
        guard value != source else { return }
        measure("exchange")
        source = value
        if visible, let value { idle[value]?.cancel() }
    }

    func run(token: String, generation: UInt64, active: Bool, publicOnly: Bool) async {
        let auth = AuthSessionCoordinator.shared
        guard active, auth.capabilityProfile?.canUseMarketDiscovery == true else { return }
        if owner != generation {
            clear()
            owner = generation
        }
        guard !denied else { return }
        #if DEBUG
        if publicOnly && snapshots.isEmpty { requestStart = ProcessInfo.processInfo.systemUptime }
        #endif
        await withTaskGroup(of: Void.self) { group in
            for provider in DiscoverSource.providers where provider.isPublicMarket == publicOnly {
                group.addTask(priority: provider.isPublicMarket ? .userInitiated : .utility) {
                    // Independent transports let private catalogs start without a timer.
                    await self.poll(provider, token, generation)
                }
            }
            await group.waitForAll()
        }
    }

    private func poll(_ provider: DiscoverSource, _ token: String, _ generation: UInt64) async {
        let auth = AuthSessionCoordinator.shared
        while !denied && !Task.isCancelled && auth.isCurrentSession(generation) && auth.capabilityProfile?.canUseMarketDiscovery == true {
            if let until = retries[provider] {
                if until > Date() {
                    do { try await Task.sleep(for: .seconds(max(0, min(120, until.timeIntervalSinceNow)))) } catch { return }
                    continue
                }
                retries.removeValue(forKey: provider)
            }
            let foreground = visible && source == provider
            #if DEBUG
            let began = ProcessInfo.processInfo.systemUptime
            #endif
            do {
                let value = try await Self.load(provider, auth.currentAccessToken ?? token, generation, foreground)
                try Task.checkCancellation()
                guard !denied, auth.isCurrentSession(generation),
                      auth.capabilityProfile?.canUseMarketDiscovery == true else { return }
                let changed = value.up.count + value.flat.count + value.down.count
                #if DEBUG
                let tick = ProcessInfo.processInfo.systemUptime
                let rows = value.up + value.flat + value.down + value.unknown
                let priced = rows.filter { $0.quote.price != nil }.count
                let now = Date().timeIntervalSince1970
                let current = rows.filter { ($0.quote.observed ?? .infinity) <= now && ($0.quote.expires ?? 0) > now }.count
                let usable = rows.filter {
                    $0.quote.price != nil && ($0.quote.observed ?? $0.quote.received ?? .infinity) <= now &&
                    ($0.quote.expires ?? 0) > now && $0.quote.delivery != "historical"
                }
                let code = 10 + (DiscoverSource.providers.firstIndex(of: provider) ?? 7)
                let eligible = rows.filter { $0.quote.eligible(at: now) }.count
                let restricted = rows.filter { $0.quote.restricted }.count
                #if os(macOS)
                if provider == .robinhood && ProcessInfo.processInfo.arguments.contains("--verify-market-inputs") {
                    let reasons = rows.compactMap { $0.quote.eligibilityReason }
                    let codes = ["account_unconfirmed", "product_unconfirmed", "product_status_unconfirmed", "account_review_required"]
                    for (index, reason) in codes.enumerated() {
                        print("[Navigation] count=\(80+index) included=\(reasons.filter { $0 == reason }.count) elapsedMs=0")
                    }
                }
                #endif
                if ProcessInfo.processInfo.arguments.contains("--verify-market-inputs") {
                    let scoped = rows.filter { ($0.quote.eligibilityExpires ?? 0) > now && $0.quote.accountId != nil && $0.quote.connectionId != nil }
                    let buys = scoped.filter { $0.quote.catalogSides?.contains("buy") == true }.count
                    let sells = scoped.filter { $0.quote.catalogSides?.contains("sell_owned") == true }.count
                    let unknown = rows.filter { $0.quote.availability == "unverified" }.count
                    let exchange = rows.filter { $0.quote.accountSurface == "crypto_com_exchange" }.count
                    print("[Navigation] count=\(code+80) included=\(buys) priced=\(sells) excluded=\(unknown) unpriced=\(exchange) elapsedMs=0")
                }
                let classified = rows.filter { $0.quote.availability != nil }.count
                print("[Navigation] count=\(code+60) included=\(eligible) priced=\(classified) excluded=\(restricted) unpriced=\(rows.count-eligible-restricted) elapsedMs=0")
                print("[Navigation] count=\(code+20) included=\(usable.count) priced=\(usable.filter { $0.quote.changePct != nil }.count) excluded=\(usable.filter { $0.quote.observed == nil }.count) elapsedMs=\((tick-began)*1000)")
                print("[Navigation] count=\(code) included=\(rows.count) priced=\(priced) excluded=\(current) unpriced=\(rows.count-changed) elapsedMs=\((tick-began)*1000)")
                let volumes = rows.filter { ($0.quote.volume ?? -1) >= 0 && $0.quote.volumeUnit != nil && $0.quote.volumeWindow != nil }.count
                let historical = rows.filter { $0.quote.delivery == "historical" }.count
                let receipts = rows.compactMap { $0.quote.received ?? $0.quote.volumeReceived }.filter { $0 > 0 && $0 <= now }
                let age = receipts.max().map { (now - $0) * 1000 } ?? 0
                print("[Navigation] count=\(code+10) included=\(volumes) priced=\(receipts.count) excluded=\(historical) elapsedMs=\(age)")
                if let requestStart, changed > 0 {
                    print("[Navigation] count=0 elapsedMs=\((tick-requestStart)*1000)")
                    self.requestStart = nil
                }
                fflush(nil)
                #endif
                if source == nil || provider == source { objectWillChange.send() }
                snapshots[provider] = value
                reindex(provider)
                if failed.contains(provider) { failed.remove(provider) }
            } catch {
                guard !Task.isCancelled, auth.isCurrentSession(generation) else { return }
                let e = error as NSError
                #if DEBUG
                let code = 10 + (DiscoverSource.providers.firstIndex(of: provider) ?? 7)
                print("[Navigation] count=\(code) statusCode=\(e.code) elapsedMs=\((ProcessInfo.processInfo.systemUptime-began)*1000)")
                fflush(nil)
                #endif
                if e.domain == "APIService" && e.code == 401 {
                    denied = true
                    clearIndexes()
                    snapshots.removeAll()
                    failed = Set(DiscoverSource.providers)
                    return
                }
                if source == nil || provider == source { objectWillChange.send() }
                if !provider.isPublicMarket || (e.domain == "APIService" && [403,404].contains(e.code)) {
                    snapshots.removeValue(forKey: provider)
                    reindex(provider)
                }
                if let delay = MarketReadRecoveryPolicy.cooldown(e, provider: provider.rawValue) {
                    retries[provider] = Date().addingTimeInterval(delay)
                    failed.insert(provider)
                    continue
                }
                failed.insert(provider)
            }
            // Wake promptly when a user selects a broker with on-demand refreshes.
            let seconds = provider == .aqua_perps ? 120 : (provider.isPublicMarket || provider == .ibkr) ? 4 : 6
            guard !Task.isCancelled, auth.isCurrentSession(generation) else { return }
            if provider.isPublicMarket || provider == .aqua_perps {
                do { try await Task.sleep(for: .seconds(seconds)) } catch { return }
                continue
            }
            if !foreground && visible && source == provider { continue }
            let wait = Task<Void, Never> { try? await Task.sleep(for: .seconds(seconds)) }
            idle[provider] = wait
            await withTaskCancellationHandler {
                await wait.value
            } onCancel: {
                wait.cancel()
            }
            if idle[provider] == wait { idle[provider] = nil }
        }
    }

    nonisolated private static func load(_ source: DiscoverSource, _ token: String, _ generation: UInt64,
                                         _ foreground: Bool) async throws -> MovementSnapshot {
        let query = source.rawValue + (foreground && (source == .match_trader || source == .robinhood) ? "&selected=true" : "")
        let bytes = try await APIService.shared.sendRequest(
            path: "/opportunity-screener/market/movements?provider=" + query,
            method: "GET", accessToken: token, label: source.isPublicMarket ? "discoverMovements" : "discoverPrivateMovements", timeoutInterval: 12,
            expectedAuthGeneration: generation)
        return try MovementSnapshot.decodeProvider(bytes, source: source)
    }
}

struct MarketDiscoveryView: View {
    let accessToken: String
    let accounts: [BrokerAccountResponse]
    let initialAccount: String?
    @State private var selected: MovementSnapshot.Item?
    @ObservedObject var feed: DiscoverFeed
    @ObservedObject private var session = AuthSessionCoordinator.shared
    @State private var expanded = Set<Int>()
    #if os(iOS)
    @FocusState private var searching: Bool
    @State private var fieldBounds = CGRect.zero
    #endif
    private func dismissSearch() {
        #if os(iOS)
        searching = false
        #endif
    }
    private var controls: String {
        [feed.source?.rawValue ?? "All", feed.search, feed.order.rawValue, feed.direction].joined(separator: "|")
    }

    var body: some View {
        if session.capabilityProfile?.canUseMarketDiscovery == true {
            let batches = feed.owner == session.sessionGeneration ? feed.catalogs : []
            let volume = batches.contains { batch in
                [batch.up, batch.flat, batch.down, batch.unknown].contains { $0.contains { $0.sortableVolume != nil } }
            }
            let groups = feed.groups(batches, order: volume ? feed.order : .movement)
            VStack(spacing: 10) {
                HStack {
                    #if os(iOS)
                    Text("Exchange").font(.caption).foregroundStyle(.secondary)
                    #endif
                    Picker("Exchange", selection: Binding(get: { feed.source }, set: feed.select)) {
                        Text("All").tag(DiscoverSource?.none)
                        ForEach(DiscoverSource.providers, id: \.self) { Text($0.title).tag(Optional($0)) }
                    }.accessibilityIdentifier("discover-exchange")
                    #if os(iOS)
                    Spacer(minLength: 0)
                    Text("Sort").font(.caption).foregroundStyle(.secondary)
                    #endif
                    Picker("Sort", selection: Binding(get: { volume ? feed.order : .movement }, set: { feed.order = $0 })) {
                        ForEach(DiscoverOrder.allCases.filter { volume || $0 != .volume }, id: \.self) {
                            Text($0.rawValue).tag($0)
                        }
                    }.accessibilityIdentifier("discover-sort")
                }.pickerStyle(.menu)
                #if os(iOS)
                .labelsHidden().lineLimit(1).minimumScaleFactor(0.75)
                #endif
                HStack {
                    Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
                    TextField("Search ticker", text: $feed.search)
                        .autocorrectionDisabled().textFieldStyle(.plain).accessibilityIdentifier("discover-search")
                        #if os(iOS)
                        .focused($searching)
                        .submitLabel(.search)
                        .onSubmit { dismissSearch() }
                        .onGeometryChange(for: CGRect.self) { $0.frame(in: .named("discoverContent")) } action: { fieldBounds = $0 }
                        #endif
                    if !feed.search.isEmpty {
                        Button { dismissSearch(); feed.search = "" } label: { Image(systemName: "xmark.circle.fill") }
                            .buttonStyle(.plain).accessibilityLabel("Clear search")
                    }
                }.padding(10).background(.quaternary, in: RoundedRectangle(cornerRadius: 10))
                Picker("Direction", selection: Binding(get: { feed.direction }, set: feed.chooseDirection)) {
                    ForEach(["Long","Short","Both"], id: \.self) { Text($0).tag($0) }
                }.pickerStyle(.segmented).labelsHidden().accessibilityIdentifier("discover-direction")
                ForEach(DiscoverSource.providers.filter { (feed.source == nil || feed.source == $0) && feed.retries[$0] != nil }, id: \.self) { source in
                    if let until = feed.retries[source] {
                        TimelineView(.periodic(from: .now, by: 1)) { tick in
                            let left = until.timeIntervalSince(tick.date)
                            if left > 0 {
                                Text("\(source.title) retries in \(Int(min(1e12, ceil(left))))s").font(.caption)
                            }
                        }
                    }
                }
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 16) {
                        if groups.isEmpty {
                            let failed = feed.source.map(feed.failed.contains) ?? (feed.failed.count == DiscoverSource.providers.count)
                            if feed.source == .aqua_perps && !failed && !batches.isEmpty && feed.search.isEmpty &&
                                batches.allSatisfy({ $0.up.isEmpty && $0.flat.isEmpty && $0.down.isEmpty && $0.unknown.isEmpty }) {
                                Text("No Aqua Perps markets are available right now.").foregroundStyle(.secondary)
                            } else if batches.isEmpty && !failed { ProgressView() }
                            else { Text(feed.search.isEmpty ? "Prices unavailable" : "No matching ticker").foregroundStyle(.secondary) }
                        }
                        ForEach(groups) { group in strip(group) }
                    }.padding(.vertical, 4)
                }.id([feed.source?.rawValue ?? "All", feed.search, feed.order.rawValue])
            }
            #if os(iOS)
            .coordinateSpace(name: "discoverContent")
            .contentShape(Rectangle())
            .simultaneousGesture(SpatialTapGesture(coordinateSpace: .named("discoverContent")).onEnded { tap in
                if searching && !fieldBounds.contains(tap.location) { dismissSearch() }
            })
            .onChange(of: feed.search) { _, text in if text.isEmpty { dismissSearch() } }
            .onChange(of: feed.source) { _, _ in dismissSearch() }
            .onChange(of: feed.order) { _, _ in dismissSearch() }
            .onChange(of: feed.direction) { _, _ in dismissSearch() }
            #endif
            .onChange(of: controls) { _, _ in expanded.removeAll() }
            .padding(.horizontal)
            .navigationDestination(isPresented: Binding(get: { selected != nil }, set: { if !$0 { selected = nil } })) {
                if let selected, feed.owner == session.sessionGeneration { destination(selected) }
            }
            .transaction { $0.animation = nil }
            .padding(.top, 12)
            .onAppear { feed.visible = true }
            .onDisappear {
                dismissSearch()
                feed.visible = false
                #if DEBUG
                feed.started = nil
                #endif
            }
            .frame(maxWidth: 1040)
            #if DEBUG
            .background(DiscoverDraw(feed: feed, key: controls, loaded: groups.contains { $0.kind < 3 } || (feed.started?.0 == "exchange" && !batches.isEmpty)))
            #endif
        }
    }

    private func strip(_ group: DiscoverStrip) -> some View {
        let tint: Color = group.kind == 0 ? .green : group.kind == 2 ? .red : .secondary
        let full = expanded.contains(group.id)
        return VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(group.title).font(.headline).foregroundStyle(tint)
                Spacer()
                if !full && group.rows.count > 10 {
                    Button("View All (\(group.rows.count))") { expanded.insert(group.id) }
                        .buttonStyle(.borderless)
                }
            }
            let items = group.rows.prefix(full ? group.rows.count : 10)
            // One clock per strip, preserving each provider's actual expiry.
            let now = Date()
            let deadlines = Set(items.compactMap { item -> Date? in
                guard let expiry = item.quote.expires, item.quote.price != nil,
                      item.quote.delivery != "historical", expiry > now.timeIntervalSince1970 else { return nil }
                return Date(timeIntervalSince1970: expiry)
            })
            let accessDeadlines = items.compactMap { item -> Date? in
                guard let expiry = item.quote.eligibilityExpires, expiry > now.timeIntervalSince1970 else { return nil }
                return Date(timeIntervalSince1970: expiry)
            }
            TimelineView(.explicit([now] + deadlines.union(accessDeadlines).sorted())) { clock in
                ScrollView(.horizontal) {
                    LazyHStack(spacing: 8) {
                        ForEach(items) { item in
                            Button {
                                dismissSearch()
                                guard session.capabilityProfile?.canUseMarketDiscovery == true,
                                      feed.owner == session.sessionGeneration,
                                      let source = DiscoverSource(rawValue: item.quote.provider),
                                      let latest = feed.snapshots[source] else { return }
                                selected = [latest.up, latest.flat, latest.down, latest.unknown].lazy
                                    .compactMap { group in group.first {
                                        !$0.quote.restricted && $0.id == item.id && $0.quote.symbol == item.quote.symbol &&
                                        $0.quote.currency == item.quote.currency && $0.quote.accountId == item.quote.accountId &&
                                        $0.quote.connectionId == item.quote.connectionId
                                    } }.first
                            } label: {
                                DiscoverTile(item: item, tint: tint, volume: feed.order == .volume, clock: clock.date)
                            }.buttonStyle(.plain).disabled(item.quote.restricted).accessibilityIdentifier("discover-" + item.id)
                        }
                    }.padding(.bottom, 6)
                }
            }
        }
    }

    @ViewBuilder private func destination(_ item: MovementSnapshot.Item) -> some View {
        let q = item.quote
        let account = accounts.first { $0.isActive && $0.id.uuidString.lowercased() == initialAccount?.lowercased() }
        if let row = item.stock {
            let stockAccount = account?.isIBKRBridgeAccount == true ? account : nil
            MarketDetailView(requestSymbol: q.symbol, displayName: row.market.name ?? q.symbol,
                tradeSymbol: q.symbol, accessToken: accessToken, broker: q.provider,
                accountKey: stockAccount?.id.uuidString, instrumentID: q.native,
                discoveryRow: row, discoveryAccount: stockAccount)
        } else {
            let exact = accounts.first { a in
                a.isActive && a.id == q.accountId && a.brokerConnectionId?.lowercased() == q.connectionId?.uuidString.lowercased()
                    && (a.broker.lowercased() == q.provider
                        || (q.provider == "aqua_perps" && a.broker.lowercased() == "aquaperps")
                        || (q.provider == "match_trader" && ProviderRefreshPolicy.identity(a.broker) == "aqua"))
            }
            TradingWorkspaceView(accessToken: accessToken, symbol: q.symbol, broker: q.provider,
                accountKey: exact?.id.uuidString,
                instrumentContext: BrokerInstrumentContext(provider: q.provider, connectionID: exact?.brokerConnectionId,
                    providerPair: q.native, canonicalSymbol: q.symbol, canonicalAsset: q.base, displayName: q.native,
                    accountID: exact?.id.uuidString, product: q.product, quoteCurrency: q.currency), followsTradeAlerts: false)
        }
    }
}

#if DEBUG
/// Measure a populated native draw without recording account or instrument data.
#if os(macOS)
private struct DiscoverDraw: NSViewRepresentable {
    let feed: DiscoverFeed
    let key: String
    let loaded: Bool
    func makeNSView(context: Context) -> Probe { Probe() }
    func updateNSView(_ view: Probe, context: Context) {
        view.feed = loaded ? feed : nil
        view.needsDisplay = true
    }
    final class Probe: NSView {
        weak var feed: DiscoverFeed?
        override func draw(_ dirtyRect: NSRect) {
            feed?.recordDraw()
        }
    }
}
#else
private struct DiscoverDraw: UIViewRepresentable {
    let feed: DiscoverFeed
    let key: String
    let loaded: Bool
    func makeUIView(context: Context) -> Probe {
        let view = Probe()
        view.isOpaque = false
        view.isUserInteractionEnabled = false
        return view
    }
    func updateUIView(_ view: Probe, context: Context) {
        view.feed = loaded ? feed : nil
        view.setNeedsDisplay()
    }
    final class Probe: UIView {
        weak var feed: DiscoverFeed?
        override func draw(_ rect: CGRect) { feed?.recordDraw() }
    }
}
#endif

private extension DiscoverFeed {
    func recordDraw() {
        guard let (action, start) = started else { return }
        started = nil
        let elapsed = (ProcessInfo.processInfo.systemUptime - start) * 1000
        let events = ["cold-feed", "cold-open", "cached-open", "direction", "exchange"]
        if let index = events.firstIndex(of: action) {
            print("[Navigation] count=\(index) elapsedMs=\(elapsed)")
            fflush(nil)
        }
    }
}
#endif

private struct DiscoverTile: View {
    let item: MovementSnapshot.Item
    let tint: Color
    let volume: Bool
    let clock: Date
    var body: some View {
        let q = item.quote
        let listing = q.provider == "ibkr" ? q.exchange.flatMap { ["NASDAQ", "NYSE", "ARCA"].contains($0) ? $0 : nil } : nil
        let venue = q.accountSurface == "crypto_com_exchange" ? "Crypto.com Exchange" : (DiscoverSource(rawValue: q.provider)?.title ?? q.provider)
        VStack(alignment: .leading, spacing: 4) {
            Text(q.symbol).font(.headline)
            HStack(spacing: 8) {
                Text(q.price.map { $0.formatted(.number.precision(.significantDigits(2...9))) + " " + q.currency } ?? "—")
                    .foregroundStyle(.yellow)
                if let n = q.changePct, q.price != nil,
                   q.delivery != "historical", (q.expires ?? 0) > max(Date(), clock).timeIntervalSince1970 {
                    Text((n > 0 ? "+" : "") + n.formatted(.number.precision(.significantDigits(1...4))) + "%")
                        .foregroundStyle(tint).bold()
                }
            }.monospacedDigit()
            HStack(spacing: 4) {
                Text([venue, listing, q.product, q.listingLabel(at: max(Date(), clock).timeIntervalSince1970)].compactMap { $0 }.joined(separator: " · ")).lineLimit(1).minimumScaleFactor(0.72)
                if q.price != nil, let note = item.freshness(max(Date(), clock)) {
                    if note == "Time unknown" {
                        Image(systemName: "clock.badge.questionmark").accessibilityLabel("Trade time unknown")
                    } else { Text("· " + note) }
                }
            }.font(.caption).foregroundStyle(.secondary)
            if volume, let value = item.sortableVolume {
                Text(value.formatted(.number.notation(.compactName)) + " " + (q.volumeUnit ?? "") + " · " + (q.volumeWindow ?? ""))
                    .font(.caption).foregroundStyle(.secondary)
            }
        }.lineLimit(1).fixedSize().frame(minWidth: 140, alignment: .leading)
        .padding(.horizontal, 12).padding(.vertical, 8)
        .background(.quaternary, in: RoundedRectangle(cornerRadius: 12))
        .contentShape(Rectangle())
    }
}
