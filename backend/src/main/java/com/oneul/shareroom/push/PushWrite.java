package com.oneul.shareroom.push;

import java.math.BigInteger;
import java.net.URI;
import java.security.spec.ECPoint;
import java.util.Base64;
import java.util.regex.Pattern;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.ApiRequest;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;

record PushWrite(String endpoint, String p256dh, String auth) {
    private static final Pattern BASE64_URL = Pattern.compile("[A-Za-z0-9_-]{1,126}={0,2}");
    private static final BigInteger P256_PRIME =
            new BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16);
    private static final BigInteger P256_B =
            new BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16);

    static PushWrite parse(JsonNode body) {
        ApiRequest.requireObjectSize(body, 2);
        String endpoint = ApiRequest.httpsUrl(ApiRequest.stringValue(body.path("endpoint")));
        if (URI.create(endpoint).getRawFragment() != null) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        JsonNode keys = body.path("keys");
        ApiRequest.requireObjectSize(keys, 2);
        String p256dh = ApiRequest.stringValue(keys.path("p256dh"));
        String auth = ApiRequest.stringValue(keys.path("auth"));
        if (!validPublicKey(p256dh) || decode(auth).length != 16) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return new PushWrite(endpoint, p256dh, auth);
    }

    static boolean validPublicKey(String encoded) {
        return publicPoint(decode(encoded)) != null;
    }

    static ECPoint publicPoint(byte[] key) {
        if (key.length != 65 || key[0] != 4) {
            return null;
        }
        BigInteger x = new BigInteger(1, key, 1, 32);
        BigInteger y = new BigInteger(1, key, 33, 32);
        // NIST P-256 has equation y² = x³ - 3x + b over its prime field.
        boolean onCurve = x.compareTo(P256_PRIME) < 0 && y.compareTo(P256_PRIME) < 0
                && y.pow(2).mod(P256_PRIME)
                        .equals(x.pow(3).subtract(x.multiply(BigInteger.valueOf(3))).add(P256_B).mod(P256_PRIME));
        return onCurve ? new ECPoint(x, y) : null;
    }

    static byte[] decode(String encoded) {
        if (BASE64_URL.matcher(encoded).matches()) {
            try {
                return Base64.getUrlDecoder().decode(encoded);
            } catch (IllegalArgumentException invalidEncoding) {
                return new byte[0];
            }
        }
        return new byte[0];
    }

    @Override
    public String toString() {
        return "PushWrite[redacted]";
    }
}
