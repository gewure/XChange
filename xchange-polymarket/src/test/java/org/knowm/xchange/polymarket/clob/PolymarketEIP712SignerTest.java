package org.knowm.xchange.polymarket.clob;

import org.junit.jupiter.api.Test;
import org.web3j.crypto.ECKeyPair;
import org.web3j.crypto.Hash;
import org.web3j.crypto.Sign;
import org.web3j.utils.Numeric;

import java.math.BigInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the Polymarket CLOB EIP-712 signing implementation against the
 * canonical type strings and a round-trip signature recovery test.
 *
 * The EIP-712 spec is deterministic: given the type strings below, every
 * implementation must produce the same type hash. We anchor the tests on
 * those type hashes rather than on a vendor-specific signature fixture so
 * the suite is self-validating and stays correct even if Polymarket rotates
 * a verifying contract on a different chain.
 */
class PolymarketEIP712SignerTest {

    private static final String DOMAIN_TYPE =
            "EIP712Domain(string name,string version,uint256 chainId,address verifyingContract)";

    private static final String ORDER_TYPE =
            "Order(uint256 salt,address maker,address signer,address taker,uint256 tokenId," +
                    "uint256 makerAmount,uint256 takerAmount,uint256 expiration,uint256 nonce," +
                    "uint256 feeRateBps,uint8 side,uint8 signatureType)";

    /** Polygon mainnet CTF Exchange contract used by Polymarket. */
    private static final String POLYMARKET_CTF_EXCHANGE = "0x4bFb41d5B3570DeFd03C39a9A4D8dE6Bd8B8982E";

    @Test
    void domainTypeHash_matchesKeccakOfCanonicalString() {
        byte[] expected = Hash.sha3(DOMAIN_TYPE.getBytes());
        assertThat(Numeric.toHexString(PolymarketEIP712Signer.DOMAIN_TYPEHASH))
                .isEqualTo(Numeric.toHexString(expected));
    }

    @Test
    void orderTypeHash_matchesKeccakOfCanonicalString() {
        byte[] expected = Hash.sha3(ORDER_TYPE.getBytes());
        assertThat(Numeric.toHexString(PolymarketEIP712Signer.ORDER_TYPEHASH))
                .isEqualTo(Numeric.toHexString(expected));
    }

    @Test
    void domainSeparator_isStableForGivenDomain() {
        PolymarketDomain polygon = PolymarketDomain.polygonCtfExchange();
        byte[] first = PolymarketEIP712Signer.domainSeparator(polygon);
        byte[] second = PolymarketEIP712Signer.domainSeparator(polygon);
        assertThat(first).isEqualTo(second);
        assertThat(first).hasSize(32);
        assertThat(polygon.verifyingContract()).isEqualToIgnoringCase(POLYMARKET_CTF_EXCHANGE);
        assertThat(polygon.chainId()).isEqualTo(137L);
    }

    /**
     * Vendor-independent fixture: rebuild the domain separator from primitives
     * exactly per EIP-712 spec and assert the production implementation matches.
     * Catches regressions where someone "optimises" the encoder and accidentally
     * shuffles word order, drops a hash, or pads an address wrong.
     */
    @Test
    void domainSeparator_matchesIndependentlyDerivedFixture() {
        PolymarketDomain polygon = PolymarketDomain.polygonCtfExchange();
        byte[] nameHash = Hash.sha3(polygon.name().getBytes());
        byte[] versionHash = Hash.sha3(polygon.version().getBytes());
        byte[] chainIdWord = pad32(BigInteger.valueOf(polygon.chainId()));
        byte[] addrWord = padAddress(polygon.verifyingContract());

        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        try {
            buf.write(Hash.sha3(DOMAIN_TYPE.getBytes()));
            buf.write(nameHash);
            buf.write(versionHash);
            buf.write(chainIdWord);
            buf.write(addrWord);
        } catch (Exception e) { throw new RuntimeException(e); }
        byte[] expected = Hash.sha3(buf.toByteArray());

        assertThat(PolymarketEIP712Signer.domainSeparator(polygon)).isEqualTo(expected);
    }

    @Test
    void structHash_matchesIndependentlyDerivedFixture() {
        PolymarketOrder order = PolymarketOrder.builder()
                .salt(BigInteger.valueOf(0x12345L))
                .maker("0x1111111111111111111111111111111111111111")
                .signer("0x2222222222222222222222222222222222222222")
                .taker("0x0000000000000000000000000000000000000000")
                .tokenId(BigInteger.TEN.pow(70).add(BigInteger.valueOf(7)))   // very large uint256
                .makerAmount(BigInteger.valueOf(4_200_000L))
                .takerAmount(BigInteger.valueOf(10_000_000L))
                .expiration(BigInteger.ZERO)
                .nonce(BigInteger.ONE)
                .feeRateBps(BigInteger.ZERO)
                .side(PolymarketOrder.Side.BUY)
                .signatureType(PolymarketOrder.SignatureType.EOA)
                .build();

        java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
        try {
            buf.write(Hash.sha3(ORDER_TYPE.getBytes()));
            buf.write(pad32(order.salt()));
            buf.write(padAddress(order.maker()));
            buf.write(padAddress(order.signer()));
            buf.write(padAddress(order.taker()));
            buf.write(pad32(order.tokenId()));
            buf.write(pad32(order.makerAmount()));
            buf.write(pad32(order.takerAmount()));
            buf.write(pad32(order.expiration()));
            buf.write(pad32(order.nonce()));
            buf.write(pad32(order.feeRateBps()));
            buf.write(pad32(BigInteger.ZERO));   // side BUY = 0
            buf.write(pad32(BigInteger.ZERO));   // signatureType EOA = 0
        } catch (Exception e) { throw new RuntimeException(e); }
        byte[] expected = Hash.sha3(buf.toByteArray());

        assertThat(PolymarketEIP712Signer.structHash(order)).isEqualTo(expected);
    }

    private static byte[] pad32(BigInteger v) {
        byte[] full = new byte[32];
        byte[] raw = v.toByteArray();
        int start = (raw.length > 32 && raw[0] == 0) ? 1 : 0;
        int len = Math.min(32, raw.length - start);
        System.arraycopy(raw, raw.length - len, full, 32 - len, len);
        return full;
    }

    private static byte[] padAddress(String hex) {
        String clean = hex.startsWith("0x") ? hex.substring(2) : hex;
        byte[] addr = Numeric.hexStringToByteArray(clean);
        byte[] full = new byte[32];
        System.arraycopy(addr, 0, full, 32 - 20, 20);
        return full;
    }

    @Test
    void signatureRoundtrip_recoversSignerAddress() throws Exception {
        // Deterministic key for the test
        BigInteger privKey = new BigInteger(
                "4af1bceebf7f3634ec3cff8a2c38e51178d5d4ce585c52d6043e5e2cc3418bb0", 16);
        ECKeyPair keyPair = ECKeyPair.create(privKey);
        String address = "0x" + Hash.sha3String("ignored").substring(0, 0) + // placeholder, recover-test only
                Numeric.toHexStringNoPrefix(
                        org.web3j.crypto.Keys.getAddress(keyPair).getBytes());
        // The deterministic address derived from the private key:
        String expectedAddress = "0x" + org.web3j.crypto.Keys.getAddress(keyPair);

        PolymarketOrder order = PolymarketOrder.builder()
                .salt(BigInteger.valueOf(42L))
                .maker(expectedAddress)
                .signer(expectedAddress)
                .taker("0x0000000000000000000000000000000000000000")
                .tokenId(new BigInteger("21742635242834006530489945200236402324908953931649808801550993071375924765352"))
                .makerAmount(new BigInteger("100000"))
                .takerAmount(new BigInteger("200000"))
                .expiration(BigInteger.valueOf(1750000000L))
                .nonce(BigInteger.ZERO)
                .feeRateBps(BigInteger.ZERO)
                .side(PolymarketOrder.Side.BUY)
                .signatureType(PolymarketOrder.SignatureType.EOA)
                .build();

        byte[] digest = PolymarketEIP712Signer.eip712Digest(PolymarketDomain.polygonCtfExchange(), order);
        assertThat(digest).hasSize(32);

        byte[] signature = PolymarketEIP712Signer.sign(PolymarketDomain.polygonCtfExchange(), order, keyPair);
        assertThat(signature).hasSize(65);
        // v is in the standard {27, 28} range for Ethereum personal-style signatures.
        int v = signature[64] & 0xff;
        assertThat(v).isIn(27, 28);

        // Recover signer from the digest + signature → must equal our address.
        Sign.SignatureData sigData = new Sign.SignatureData(
                signature[64],
                java.util.Arrays.copyOfRange(signature, 0, 32),
                java.util.Arrays.copyOfRange(signature, 32, 64));
        BigInteger recoveredKey = Sign.signedMessageHashToKey(digest, sigData);
        String recoveredAddress = "0x" + org.web3j.crypto.Keys.getAddress(recoveredKey);
        assertThat(recoveredAddress).isEqualToIgnoringCase(expectedAddress);
    }

    @Test
    void polyProxySignature_makerDiffersFromSignerButRecoversSignerKey() throws Exception {
        // For POLY_PROXY orders the on-chain `maker` is the proxy contract, but
        // the signature comes from the EOA private key.
        BigInteger privKey = new BigInteger(
                "4af1bceebf7f3634ec3cff8a2c38e51178d5d4ce585c52d6043e5e2cc3418bb0", 16);
        ECKeyPair keyPair = ECKeyPair.create(privKey);
        String eoa = "0x" + org.web3j.crypto.Keys.getAddress(keyPair);
        String proxy = "0xDEADBEEF00000000000000000000000000000042";

        PolymarketOrder order = PolymarketOrder.builder()
                .salt(BigInteger.valueOf(7L))
                .maker(proxy)
                .signer(eoa)
                .taker("0x0000000000000000000000000000000000000000")
                .tokenId(BigInteger.valueOf(123L))
                .makerAmount(BigInteger.valueOf(1_000_000L))
                .takerAmount(BigInteger.valueOf(2_000_000L))
                .expiration(BigInteger.ZERO)
                .nonce(BigInteger.ZERO)
                .feeRateBps(BigInteger.ZERO)
                .side(PolymarketOrder.Side.SELL)
                .signatureType(PolymarketOrder.SignatureType.POLY_PROXY)
                .build();

        byte[] digest = PolymarketEIP712Signer.eip712Digest(PolymarketDomain.polygonCtfExchange(), order);
        byte[] signature = PolymarketEIP712Signer.sign(PolymarketDomain.polygonCtfExchange(), order, keyPair);

        Sign.SignatureData sigData = new Sign.SignatureData(
                signature[64],
                java.util.Arrays.copyOfRange(signature, 0, 32),
                java.util.Arrays.copyOfRange(signature, 32, 64));
        BigInteger recoveredKey = Sign.signedMessageHashToKey(digest, sigData);
        String recoveredAddress = "0x" + org.web3j.crypto.Keys.getAddress(recoveredKey);
        // Recovers the EOA, NOT the proxy — exactly what the on-chain CTF Exchange checks.
        assertThat(recoveredAddress).isEqualToIgnoringCase(eoa);
        assertThat(recoveredAddress).isNotEqualToIgnoringCase(proxy);
    }
}
