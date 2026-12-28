import Foundation

extension APIService {
    func fetchAdminOperations(accessToken: String) async throws -> AdminOperationsSnapshot {
        do {
            let data = try await sendRequest(path: "/admin/auto-trader/snapshot", method: "GET",
                                            accessToken: accessToken, label: "adminOperationsSnapshot")
            let value = try JSONDecoder().decode(AdminOperationsSnapshot.self, from: data)
            #if DEBUG
            print("[Navigation] count=94 included=\(value.watch.count) priced=\(value.watch.filter(\.enabled).count) excluded=\(value.feed.events.count) elapsedMs=0")
            fflush(nil)
            #endif
            return value
        } catch {
            #if DEBUG
            print("[Navigation] count=94 statusCode=\((error as NSError).code) included=\(error is DecodingError ? 1 : 0) elapsedMs=0")
            fflush(nil)
            #endif
            throw error
        }
    }
    func fetchAdminOperationsEvents(accessToken: String, cursor: String) async throws -> OperationsFeed {
        var components = URLComponents()
        components.queryItems = [URLQueryItem(name: "limit", value: "30"), URLQueryItem(name: "cursor", value: cursor)]
        let data = try await sendRequest(path: "/admin/auto-trader/events?" + (components.percentEncodedQuery ?? ""),
                                        method: "GET", accessToken: accessToken, label: "adminOperationsEvents")
        return try JSONDecoder().decode(OperationsFeed.self, from: data)
    }
    func saveAdminWatch(accessToken: String, revision: Int, items: [OperationsWatch]) async throws {
        struct Item: Encodable { let id: String; let enabled: Bool; let priority: Int }
        struct Body: Encodable { let revision: Int; let instruments: [Item] }
        let body = try JSONEncoder().encode(Body(revision: revision, instruments: items.map {
            Item(id: $0.id, enabled: $0.enabled, priority: $0.priority)
        }))
        _ = try await sendRequest(path: "/admin/auto-trader/watch-universe", method: "PUT",
                                  accessToken: accessToken, body: body, label: "adminObservationPreferences")
    }
}

extension APIService {
    func fetchBrokerOperationsEvidence(accessToken: String, cursor: [String]?) async throws -> BrokerOperationsEvidence {
        var components = URLComponents()
        var query = [URLQueryItem(name: "limit", value: "30")]
        if let cursor {
            let data = try JSONEncoder().encode(cursor)
            query.append(URLQueryItem(name: "cursor", value: String(decoding: data, as: UTF8.self)))
        }
        components.queryItems = query
        let data = try await sendRequest(path: "/admin/auto-trader/broker-evidence?" + (components.percentEncodedQuery ?? ""),
                                         method: "GET", accessToken: accessToken, label: "brokerEvidence")
        return try JSONDecoder().decode(BrokerOperationsEvidence.self, from: data)
    }
}

extension APIService {
    func fetchTraderObservations(accessToken: String) async throws -> TraderObservations {
        let data = try await sendRequest(path: "/admin/auto-trader/trade-observations", method: "GET", accessToken: accessToken, label: "tradeObservations")
        return try JSONDecoder().decode(TraderObservations.self, from: data)
    }
    func recordTraderIntent(accessToken: String, observationID: String, intent: String, requestID: UUID) async throws {
        struct Body: Encodable { let observation_id, request_id, intent: String }
        let body = try JSONEncoder().encode(Body(observation_id: observationID, request_id: requestID.uuidString, intent: intent))
        _ = try await sendRequest(path: "/admin/auto-trader/control-intents", method: "POST", accessToken: accessToken, body: body, label: "auditControlIntent")
    }
}

extension APIService {
    func ownerRegistry(accessToken: String, generation: UInt64,
                       selected: OwnerRegistry.Account?) async throws -> OwnerRegistry {
        var path = "/admin/auto-trader/account-registry"
        if let account = selected {
            guard let connection = account.connection_id else { throw OwnerRegistry.Issue.mismatch }
            path += "?account_id=\(account.id)&connection_id=\(connection)"
        }
        let data = try await sendRequest(path: path, method: "GET", accessToken: accessToken,
                                         label: "ownerRegistry", expectedAuthGeneration: generation)
        try Task.checkCancellation()
        guard AuthSessionCoordinator.shared.isCurrentSession(generation) else { throw CancellationError() }
        return try OwnerRegistry.decode(data, selected: selected)
    }
}

extension APIService {
    func krakenCapital(_ ids: [String: [UUID]], generation: UInt64) async throws -> KrakenCapitalReview {
        let session = AuthSessionCoordinator.shared
        guard session.isCurrentSession(generation) else { throw CancellationError() }
        let token = try await session.validAccessToken()
        let data = try await sendRequest(path: "/admin/auto-trader/kraken/capital-review",
            method: "POST", accessToken: token, body: try JSONEncoder().encode(ids),
            label: "ownerKrakenRead", timeoutInterval: 32, allowsAuthRefresh: false,
            expectedAuthGeneration: generation)
        guard session.isCurrentSession(generation) else { throw CancellationError() }
        return try KrakenCapitalReview.checked(data, expected: ids)
    }
}

extension APIService {
    func rossReview(accessToken: String, generation: UInt64, account: UUID, connection: UUID) async throws -> RossReview {
        let data = try await sendRequest(
            path: "/admin/auto-trader/ross-picks?account_id=\(account)&connection_id=\(connection)",
            method: "GET", accessToken: accessToken, label: "rossReview", expectedAuthGeneration: generation)
        try Task.checkCancellation()
        guard AuthSessionCoordinator.shared.isCurrentSession(generation) else { throw CancellationError() }
        return try RossReview.checked(data, account: account, connection: connection)
    }
}

#if DEBUG && os(macOS)
extension APIService {
    func verifyMarketInputs(accessToken: String) async {
        struct LabRead: Decodable {
            struct Evidence: Decodable {
                struct Group: Decodable {
                    let provider: String
                    let up, down, neutral, receipt_only: Int
                    let account_eligible, catalog_buy, catalog_sell_owned: Int?
                }
                let action: String
                let execution_authorized, training_eligible: Bool
                let groups: [Group]
                let identity_match, observation_match: Bool?
            }
            let ledger_unavailable, market_unavailable: String?
            let market_evidence: Evidence?
        }
        do {
            let data = try await sendRequest(path: "/admin/auto-trader/trading-lab", method: "GET",
                                             accessToken: accessToken, label: "verifyMarketInputs")
            let read = try JSONDecoder().decode(LabRead.self, from: data)
            let codes = ["RELATION_EVENT", "COLUMN_EVENT", "ACCESS_EVENT", "LEDGER_PROJECTION",
                         "LOCAL_OTHER", "SQL_EVENT", "TIMEOUT_EVENT", "MARKET_PROJECTION"]
            let issue = read.ledger_unavailable ?? read.market_unavailable
            let status = issue.map { (codes.firstIndex(of: $0) ?? codes.count) + 1 } ?? 0
            print("[Navigation] count=58 included=\(status) priced=\(read.market_evidence == nil ? 0 : 1) elapsedMs=0")
            guard let evidence = read.market_evidence else { throw URLError(.cannotParseResponse) }
            guard evidence.action == "NO_TRADE", !evidence.execution_authorized,
                  !evidence.training_eligible else { throw URLError(.badServerResponse) }
            let matched = evidence.identity_match == true
            let buys = evidence.groups.reduce(0) { $0 + ($1.catalog_buy ?? 0) }
            let sells = evidence.groups.reduce(0) { $0 + ($1.catalog_sell_owned ?? 0) }
            print("[Navigation] count=89 included=\(evidence.observation_match == true ? 1 : 0) priced=\(buys) excluded=\(sells) elapsedMs=0")
            let eligible = evidence.groups.reduce(0) { $0 + ($1.account_eligible ?? 0) }
            print("[Navigation] count=79 included=\(matched ? 1 : 0) priced=\(eligible) elapsedMs=0")
            for (index, source) in DiscoverSource.providers.enumerated() {
                let groups = evidence.groups.filter { $0.provider == source.rawValue }
                let count = groups.reduce(0) { $0 + $1.up + $1.down + $1.neutral }
                let receipts = groups.reduce(0) { $0 + $1.receipt_only }
                print("[Navigation] count=\(50+index) included=\(count) priced=\(receipts) elapsedMs=0")
            }
        } catch {
            print("[Navigation] count=59 statusCode=\((error as NSError).code) elapsedMs=0")
        }
        fflush(nil)
    }
}
#endif
