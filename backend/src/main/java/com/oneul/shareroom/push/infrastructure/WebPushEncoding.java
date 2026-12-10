package com.oneul.shareroom.push.infrastructure;

import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPrivateKeySpec;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.InvalidKeySpecException;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.oneul.shareroom.push.domain.PushKeys;

final class WebPushEncoding {
    private static final ECGenParameterSpec P256 = new ECGenParameterSpec("secp256r1");
    private static final int RECORD_SIZE = 4096;
    private final ECParameterSpec parameters;
    private final SecureRandom random = new SecureRandom();

    WebPushEncoding() throws GeneralSecurityException {
        var named = AlgorithmParameters.getInstance("EC");
        named.init(P256);
        parameters = named.getParameterSpec(ECParameterSpec.class);
    }

    PrivateKey privateKey(byte[] raw) throws GeneralSecurityException {
        var scalar = new BigInteger(1, raw);
        if (raw.length != 32 || scalar.signum() == 0 || scalar.compareTo(parameters.getOrder()) >= 0) {
            throw new InvalidKeySpecException("Invalid P-256 scalar");
        }
        return KeyFactory.getInstance("EC").generatePrivate(new ECPrivateKeySpec(scalar, parameters));
    }

    PublicKey publicKey(byte[] raw) throws GeneralSecurityException {
        var point = PushKeys.publicPoint(raw);
        if (point == null) {
            throw new InvalidKeySpecException("Invalid P-256 public key");
        }
        return KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(point, parameters));
    }

    static byte[] sign(PrivateKey key, byte[] data) throws GeneralSecurityException {
        var signature = Signature.getInstance("SHA256withECDSAinP1363Format");
        signature.initSign(key);
        signature.update(data);
        return signature.sign();
    }

    byte[] encrypt(byte[] receiver, byte[] auth, byte[] payload) throws GeneralSecurityException {
        var keyGenerator = KeyPairGenerator.getInstance("EC");
        keyGenerator.initialize(P256, random);
        byte[] salt = new byte[16];
        random.nextBytes(salt);
        return encrypt(receiver, auth, payload, keyGenerator.generateKeyPair(), salt);
    }

    // RFC 8291 uses one aes128gcm record and a fresh server key for each message.
    byte[] encrypt(byte[] receiver, byte[] auth, byte[] payload, KeyPair sender, byte[] salt)
            throws GeneralSecurityException {
        if (auth.length != 16 || salt.length != 16 || payload.length > 3993) {
            throw new GeneralSecurityException("Invalid Web Push input");
        }
        byte[] senderKey = uncompressed((ECPublicKey) sender.getPublic());
        var agreement = KeyAgreement.getInstance("ECDH");
        agreement.init(sender.getPrivate());
        agreement.doPhase(publicKey(receiver), true);

        byte[] info = ByteBuffer.allocate(14 + receiver.length + senderKey.length)
                .put(ascii("WebPush: info\0")).put(receiver).put(senderKey).array();
        byte[] inputKey = hkdfExpand(hmac(auth, agreement.generateSecret()), info, 32);
        byte[] messageKey = hmac(salt, inputKey);
        byte[] aesKey = hkdfExpand(messageKey, ascii("Content-Encoding: aes128gcm\0"), 16);
        byte[] nonce = hkdfExpand(messageKey, ascii("Content-Encoding: nonce\0"), 12);
        byte[] plaintext = Arrays.copyOf(payload, payload.length + 1);
        plaintext[payload.length] = 2;

        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(aesKey, "AES"), new GCMParameterSpec(128, nonce));
        byte[] ciphertext = cipher.doFinal(plaintext);
        return ByteBuffer.allocate(salt.length + Integer.BYTES + 1 + senderKey.length + ciphertext.length)
                .put(salt).putInt(RECORD_SIZE).put((byte) senderKey.length).put(senderKey).put(ciphertext).array();
    }

    private static byte[] hkdfExpand(byte[] key, byte[] info, int length) throws GeneralSecurityException {
        byte[] input = Arrays.copyOf(info, info.length + 1);
        input[info.length] = 1;
        return Arrays.copyOf(hmac(key, input), length);
    }

    private static byte[] hmac(byte[] key, byte[] input) throws GeneralSecurityException {
        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(input);
    }

    private static byte[] uncompressed(ECPublicKey key) {
        return ByteBuffer.allocate(65).put((byte) 4)
                .put(coordinate(key.getW().getAffineX())).put(coordinate(key.getW().getAffineY())).array();
    }

    private static byte[] coordinate(BigInteger coordinate) {
        byte[] raw = coordinate.toByteArray();
        int length = Math.min(raw.length, 32);
        byte[] padded = new byte[32];
        System.arraycopy(raw, raw.length - length, padded, padded.length - length, length);
        return padded;
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }
}
