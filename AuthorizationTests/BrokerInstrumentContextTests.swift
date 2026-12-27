import XCTest
@testable import ChaseINGreenAuthorization

final class BrokerInstrumentContextTests: XCTestCase {
    func testExactHoldingIdentityPreservesProviderPairAndConnection() {
        let context = BrokerInstrumentContext(
            provider: "kraken",
            connectionID: "business",
            providerPair: "PEPEUSD",
            canonicalSymbol: "PEPE-USD",
            canonicalAsset: "PEPE",
            displayName: "Pepe"
        )
        XCTAssertEqual(context?.connectionID, "business")
        XCTAssertEqual(context?.providerPair, "PEPEUSD")
        XCTAssertEqual(context?.canonicalSymbol, "PEPE-USD")
    }

    func testManualActivityDoesNotManufactureBrokerContext() {
        XCTAssertNil(BrokerInstrumentContext(
            provider: "manual",
            connectionID: nil,
            providerPair: nil,
            canonicalSymbol: "BRENT",
            canonicalAsset: nil,
            displayName: "Brent"
        ))
    }

    func testExpectedKrakenHoldingsOwnOnlyTheirExactInstrument() {
        for asset in ["BTC", "ETH", "PEPE", "SOL", "HBAR"] {
            let context = BrokerInstrumentContext(
                provider: "kraken",
                connectionID: "personal",
                providerPair: "\(asset)USD",
                canonicalSymbol: "\(asset)-USD",
                canonicalAsset: asset,
                displayName: asset
            )
            XCTAssertTrue(context?.owns(canonicalSymbol: "\(asset)-USD") == true)
            XCTAssertFalse(context?.owns(canonicalSymbol: "BRENT") == true)
        }
    }
}

extension BrokerInstrumentContextTests {
    func testDiscoverQuoteScopeIncludesContractAndSettlement() throws {
        func key(_ product: String, _ currency: String) throws -> String {
            try XCTUnwrap(BrokerInstrumentContext(provider: "crypto_com", connectionID: nil,
                providerPair: "PAIR", canonicalSymbol: "PAIR", canonicalAsset: nil,
                displayName: "PAIR", product: product, quoteCurrency: currency)).cacheKey(principal: "user")
        }
        XCTAssertNotEqual(try key("PERPETUAL", "USD"), try key("CCY_PAIR", "USD"))
        XCTAssertNotEqual(try key("PERPETUAL", "USD"), try key("PERPETUAL", "USDT"))
    }
}
