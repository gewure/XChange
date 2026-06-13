package org.knowm.xchange.polymarket.clob;

/**
 * EIP-712 domain for the Polymarket CTF Exchange.
 *
 * Polymarket pins the verifying-contract to its CTF Exchange on Polygon
 * mainnet; the values below are static configuration baked into the
 * Polymarket py-clob-client and the on-chain contract.
 */
public final class PolymarketDomain {

    private final String name;
    private final String version;
    private final long chainId;
    private final String verifyingContract;

    public PolymarketDomain(String name, String version, long chainId, String verifyingContract) {
        this.name = name;
        this.version = version;
        this.chainId = chainId;
        this.verifyingContract = verifyingContract;
    }

    public String name() { return name; }
    public String version() { return version; }
    public long chainId() { return chainId; }
    public String verifyingContract() { return verifyingContract; }

    /**
     * Polygon mainnet Polymarket CTF Exchange.
     * <p>
     * Verifying contract {@code 0x4bFb41d5B3570DeFd03C39a9A4D8dE6Bd8B8982E} is
     * the production CTF Exchange address.
     */
    public static PolymarketDomain polygonCtfExchange() {
        return new PolymarketDomain(
                "Polymarket CTF Exchange",
                "1",
                137L,
                "0x4bFb41d5B3570DeFd03C39a9A4D8dE6Bd8B8982E");
    }
}
