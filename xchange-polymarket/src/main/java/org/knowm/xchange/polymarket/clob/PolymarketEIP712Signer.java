package org.knowm.xchange.polymarket.clob;

import org.web3j.crypto.ECKeyPair;
import org.web3j.crypto.Hash;
import org.web3j.crypto.Sign;
import org.web3j.utils.Numeric;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;

/**
 * EIP-712 signer for Polymarket CLOB orders.
 *
 * Pre-computes the canonical type hashes for the Polymarket Order struct and
 * the EIP712Domain, then exposes {@link #sign(PolymarketDomain, PolymarketOrder, ECKeyPair)}
 * which produces a 65-byte {@code r || s || v} signature compatible with the
 * CTF Exchange contract's {@code recover()}.
 *
 * EIP-712 reference:
 *   final = keccak256(0x1901 || domainSeparator || structHash(order))
 *
 * The struct hash for a fixed-types-only struct (no strings, no bytes, no
 * nested structs) is simply
 *   keccak256(typeHash || abi.encode(field1, field2, ...))
 * where every word is 32 bytes left-padded.
 */
public final class PolymarketEIP712Signer {

    public static final byte[] DOMAIN_TYPEHASH = Hash.sha3(
            "EIP712Domain(string name,string version,uint256 chainId,address verifyingContract)"
                    .getBytes());

    public static final byte[] ORDER_TYPEHASH = Hash.sha3(
            ("Order(uint256 salt,address maker,address signer,address taker,uint256 tokenId,"
                    + "uint256 makerAmount,uint256 takerAmount,uint256 expiration,uint256 nonce,"
                    + "uint256 feeRateBps,uint8 side,uint8 signatureType)").getBytes());

    private PolymarketEIP712Signer() {}

    public static byte[] domainSeparator(PolymarketDomain d) {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(32 * 5);
            buf.write(DOMAIN_TYPEHASH);
            buf.write(Hash.sha3(d.name().getBytes()));
            buf.write(Hash.sha3(d.version().getBytes()));
            buf.write(toUint256(BigInteger.valueOf(d.chainId())));
            buf.write(addressTo32(d.verifyingContract()));
            return Hash.sha3(buf.toByteArray());
        } catch (java.io.IOException ioe) {
            throw new IllegalStateException("Unreachable: ByteArrayOutputStream.write doesn't throw", ioe);
        }
    }

    public static byte[] structHash(PolymarketOrder o) {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(32 * 13);
            buf.write(ORDER_TYPEHASH);
            buf.write(toUint256(o.salt()));
            buf.write(addressTo32(o.maker()));
            buf.write(addressTo32(o.signer()));
            buf.write(addressTo32(o.taker()));
            buf.write(toUint256(o.tokenId()));
            buf.write(toUint256(o.makerAmount()));
            buf.write(toUint256(o.takerAmount()));
            buf.write(toUint256(o.expiration()));
            buf.write(toUint256(o.nonce()));
            buf.write(toUint256(o.feeRateBps()));
            buf.write(toUint256(BigInteger.valueOf(o.side() == PolymarketOrder.Side.BUY ? 0 : 1)));
            buf.write(toUint256(BigInteger.valueOf(o.signatureType().value())));
            return Hash.sha3(buf.toByteArray());
        } catch (java.io.IOException ioe) {
            throw new IllegalStateException("Unreachable: ByteArrayOutputStream.write doesn't throw", ioe);
        }
    }

    public static byte[] eip712Digest(PolymarketDomain d, PolymarketOrder o) {
        try {
            ByteArrayOutputStream buf = new ByteArrayOutputStream(2 + 32 + 32);
            buf.write(new byte[]{0x19, 0x01});
            buf.write(domainSeparator(d));
            buf.write(structHash(o));
            return Hash.sha3(buf.toByteArray());
        } catch (java.io.IOException ioe) {
            throw new IllegalStateException("Unreachable", ioe);
        }
    }

    /**
     * Returns a 65-byte {@code r || s || v} signature where {@code v} is 27 or 28.
     */
    public static byte[] sign(PolymarketDomain d, PolymarketOrder o, ECKeyPair signer) {
        byte[] digest = eip712Digest(d, o);
        // signMessage(message, keyPair, needToHash=false) — the digest is already hashed.
        Sign.SignatureData sig = Sign.signMessage(digest, signer, false);
        byte[] r = sig.getR();
        byte[] s = sig.getS();
        byte v = sig.getV()[0];
        byte[] out = new byte[65];
        System.arraycopy(r, 0, out, 0, 32);
        System.arraycopy(s, 0, out, 32, 32);
        out[64] = v;
        return out;
    }

    /** Convenience: hex-encoded 0x-prefixed signature. */
    public static String signHex(PolymarketDomain d, PolymarketOrder o, ECKeyPair signer) {
        return Numeric.toHexString(sign(d, o, signer));
    }

    // ──────────────────────────────────────────────────────────────────────
    // Internal ABI encoding helpers — fixed-types only (uint256 and address).
    // Each value is a 32-byte big-endian, zero-padded word.
    // ──────────────────────────────────────────────────────────────────────

    private static byte[] toUint256(BigInteger v) {
        if (v.signum() < 0) {
            throw new IllegalArgumentException("uint256 cannot be negative: " + v);
        }
        byte[] full = new byte[32];
        byte[] raw = v.toByteArray();
        // raw may have a leading sign byte; strip it if so.
        int start = (raw.length > 32 && raw[0] == 0) ? 1 : 0;
        int len = Math.min(32, raw.length - start);
        System.arraycopy(raw, raw.length - len, full, 32 - len, len);
        return full;
    }

    private static byte[] addressTo32(String hexAddress) {
        if (hexAddress == null) {
            throw new IllegalArgumentException("address is null");
        }
        String clean = hexAddress.startsWith("0x") || hexAddress.startsWith("0X")
                ? hexAddress.substring(2) : hexAddress;
        if (clean.length() != 40) {
            throw new IllegalArgumentException("address must be 20 bytes hex: " + hexAddress);
        }
        byte[] addr = Numeric.hexStringToByteArray(clean);
        byte[] full = new byte[32];
        System.arraycopy(addr, 0, full, 32 - 20, 20);
        return full;
    }
}
