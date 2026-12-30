import Foundation
import XCTest
@testable import ChaseINGreenAuthorization

final class DiscoverStripTests: XCTestCase {
    func testCustomerListingAndProviderCooldown() throws {
        XCTAssertEqual(DiscoverSource.providers.map(\.rawValue),
                       ["ibkr","robinhood","crypto_com","match_trader","kraken","coinbase","aqua_perps"])
        let sample = #"{"provider":"ibkr","candidates":[],"execution_authority":false,"instruments":[{"native":"320227571","symbol":"QQQ","currency":"USD","product":"STK","provider":"ibkr","listing_scope":"public","availability":"market_only","execution_authority":false,"price":null}]}"#
        let snapshot = try MovementSnapshot.decodeProvider(Data(sample.utf8), source: .ibkr)
        let item = try XCTUnwrap(snapshot.unknown.first)
        XCTAssertNil(item.quote.accountId)
        XCTAssertNil(item.quote.price)
        XCTAssertEqual(item.quote.native, "320227571")
        for direction in ["Long","Short","Both"] {
            XCTAssertEqual(DiscoverStrip.groups([snapshot], query: "QQQ", order: .ticker, direction: direction).first?.kind, 4)
        }
        let error = NSError(domain: "APIService", code: 429, userInfo: ["retry_after_seconds": 164.0])
        XCTAssertEqual(MarketReadRecoveryPolicy.cooldown(error, provider: "aqua"), 164)
        XCTAssertNil(MarketReadRecoveryPolicy.cooldown(NSError(domain:"APIService",code:503), provider:"aqua"))
    }


    private func feed(_ symbols: [String], source: DiscoverSource = .coinbase) throws -> MovementSnapshot {
        let rows = symbols.enumerated().map { i, symbol -> MovementSnapshot.Quote in
            let missing = symbol == "BTC"
            var row = MovementSnapshot.Quote(native: symbol, symbol: symbol, currency: "USD",
                product: "spot", provider: source.rawValue, price: missing ? nil : Double(i + 10),
                changePct: missing ? nil : Double(symbol == "BTC-USD" ? 1 : 50 + i),
                observed: 10, expires: 15, executionAuthority: false)
            if i.isMultiple(of: 2) {
                row.volume = Double(i)
                row.volumeUnit = "USD"
                row.volumeWindow = "24h"
            }
            return row
        }
        return try MovementSnapshot(.init(provider: source.rawValue, candidates: [], instruments: rows,
            executionAuthority: false), source: source)
    }
    func testFullCatalogAndPriority() throws {
        let f = try feed((0..<205).map { "ZZ\($0)-USD" } + ["ETH-BTC", "WBTC-USD", "BTC-USD", "BTC", "XRP-USD"])
        let g = try feed(["BTCUSD","XBT-USD","BTCUSD-PERP"],source:.robinhood)
        for order in DiscoverOrder.allCases {
            let strips = DiscoverStrip.groups([f,g],query:" btc ",order:order,direction:"Both")
            XCTAssertEqual(strips.first?.rows.first?.quote.symbol,"BTC")
            let symbols = try XCTUnwrap(strips.first { $0.kind == 0 }).rows.map { $0.quote.symbol }
            XCTAssertEqual(Set(symbols),["BTC-USD","BTCUSD","XBT-USD","BTCUSD-PERP"])
            XCTAssertEqual(Set(strips.last!.rows.map { $0.quote.symbol }),["ETH-BTC","WBTC-USD"])
            XCTAssertEqual(symbols.count,4)
        }
        for search in ["ETH","XRP","ZZ204","btc-usd"] {
            let item = try XCTUnwrap(DiscoverStrip.groups([f],query:search,order:.movement,direction:"Both").first?.rows.first)
            XCTAssertTrue(item.quote.symbol.hasPrefix(search.uppercased()))
            XCTAssertEqual(item.freshness(Date()),"Stale")
        }
        XCTAssertEqual(DiscoverStrip.groups([f],query:"BTC",order:.ticker,direction:"Short").first?.rows.first?.quote.symbol,"BTC")
    }

    func testSortingIncludesMissingVolumeAndRetainsProviderIdentity() throws {
        let f = try feed(["Z-USD","A-USD","BTC-USD"])
        let g = try feed(["BTC-USD"],source:.robinhood)
        func sorted(_ order: DiscoverOrder) -> [String] {
            DiscoverStrip.groups([f],query:"",order:order,direction:"Both")[0].rows.map { $0.quote.symbol }
        }
        XCTAssertEqual(sorted(.movement),["A-USD","Z-USD","BTC-USD"])
        XCTAssertEqual(sorted(.ticker),["A-USD","BTC-USD","Z-USD"])
        XCTAssertEqual(sorted(.price),["BTC-USD","A-USD","Z-USD"])
        XCTAssertEqual(sorted(.volume),["BTC-USD","Z-USD","A-USD"])
        let matches = DiscoverStrip.groups([f,g],query:"BTC",order:.ticker,direction:"Both")[0].rows
        XCTAssertEqual(Set(matches.map(\.id)).count,2)
    }
}
