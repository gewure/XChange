package org.knowm.xchange.polymarket.clob;

import java.math.BigInteger;

/**
 * Polymarket CLOB order matching the on-chain {@code Order} struct used
 * by the CTF Exchange. Field layout, types and ordering are EIP-712
 * sensitive — they must match the canonical Order type string used to
 * derive {@link PolymarketEIP712Signer#ORDER_TYPEHASH}.
 */
public final class PolymarketOrder {

    public enum Side { BUY, SELL }

    public enum SignatureType {
        EOA(0), POLY_PROXY(1), POLY_GNOSIS_SAFE(2);

        private final int value;
        SignatureType(int value) { this.value = value; }
        public int value() { return value; }

        public static SignatureType fromValue(int v) {
            for (SignatureType s : values()) if (s.value == v) return s;
            throw new IllegalArgumentException("Unknown signature type: " + v);
        }
    }

    private final BigInteger salt;
    private final String maker;
    private final String signer;
    private final String taker;
    private final BigInteger tokenId;
    private final BigInteger makerAmount;
    private final BigInteger takerAmount;
    private final BigInteger expiration;
    private final BigInteger nonce;
    private final BigInteger feeRateBps;
    private final Side side;
    private final SignatureType signatureType;

    private PolymarketOrder(Builder b) {
        this.salt = b.salt;
        this.maker = b.maker;
        this.signer = b.signer;
        this.taker = b.taker;
        this.tokenId = b.tokenId;
        this.makerAmount = b.makerAmount;
        this.takerAmount = b.takerAmount;
        this.expiration = b.expiration;
        this.nonce = b.nonce;
        this.feeRateBps = b.feeRateBps;
        this.side = b.side;
        this.signatureType = b.signatureType;
    }

    public BigInteger salt() { return salt; }
    public String maker() { return maker; }
    public String signer() { return signer; }
    public String taker() { return taker; }
    public BigInteger tokenId() { return tokenId; }
    public BigInteger makerAmount() { return makerAmount; }
    public BigInteger takerAmount() { return takerAmount; }
    public BigInteger expiration() { return expiration; }
    public BigInteger nonce() { return nonce; }
    public BigInteger feeRateBps() { return feeRateBps; }
    public Side side() { return side; }
    public SignatureType signatureType() { return signatureType; }

    public static Builder builder() { return new Builder(); }

    public static final class Builder {
        private BigInteger salt;
        private String maker;
        private String signer;
        private String taker = "0x0000000000000000000000000000000000000000";
        private BigInteger tokenId;
        private BigInteger makerAmount;
        private BigInteger takerAmount;
        private BigInteger expiration = BigInteger.ZERO;
        private BigInteger nonce = BigInteger.ZERO;
        private BigInteger feeRateBps = BigInteger.ZERO;
        private Side side;
        private SignatureType signatureType = SignatureType.EOA;

        public Builder salt(BigInteger v) { this.salt = v; return this; }
        public Builder maker(String v) { this.maker = v; return this; }
        public Builder signer(String v) { this.signer = v; return this; }
        public Builder taker(String v) { this.taker = v; return this; }
        public Builder tokenId(BigInteger v) { this.tokenId = v; return this; }
        public Builder makerAmount(BigInteger v) { this.makerAmount = v; return this; }
        public Builder takerAmount(BigInteger v) { this.takerAmount = v; return this; }
        public Builder expiration(BigInteger v) { this.expiration = v; return this; }
        public Builder nonce(BigInteger v) { this.nonce = v; return this; }
        public Builder feeRateBps(BigInteger v) { this.feeRateBps = v; return this; }
        public Builder side(Side v) { this.side = v; return this; }
        public Builder signatureType(SignatureType v) { this.signatureType = v; return this; }

        public PolymarketOrder build() {
            if (salt == null || maker == null || signer == null || taker == null
                    || tokenId == null || makerAmount == null || takerAmount == null
                    || expiration == null || nonce == null || feeRateBps == null || side == null
                    || signatureType == null) {
                throw new IllegalStateException("PolymarketOrder requires every field to be set");
            }
            return new PolymarketOrder(this);
        }
    }
}
