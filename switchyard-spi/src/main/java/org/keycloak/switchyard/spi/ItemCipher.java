// SPDX-License-Identifier: Apache-2.0
package org.keycloak.switchyard.spi;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Objects;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.exc.InvalidTypeIdException;
import org.keycloak.switchyard.common.AssociatedData;
import org.keycloak.switchyard.common.ClearFields;
import org.keycloak.switchyard.common.SwitchyardBatch;
import org.keycloak.switchyard.common.SwitchyardItem;
import org.keycloak.switchyard.common.SwitchyardPayload;

/**
 * Encrypts and decrypts the body of an item with AES-256-GCM, a 96-bit random nonce and a 128-bit tag (R-SPI-66).
 * The key never leaves the node; batches name it by its key ID (R-SPI-67, D-108).
 */
public final class ItemCipher {

    public static final int KEY_BYTES = 32;
    static final int NONCE_BYTES = 12;
    static final int TAG_BITS = 128;
    private static final String KEY_ID_LABEL = "switchyard-key-id";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final ObjectWriter PAYLOAD_WRITER = MAPPER.writerFor(SwitchyardPayload.class);

    private final SecretKey key;
    private final String keyId;

    public ItemCipher(SecretKey key) {
        if (key.getEncoded() == null || key.getEncoded().length != KEY_BYTES) {
            throw new IllegalArgumentException("the encryption key must have " + KEY_BYTES + " bytes");
        }
        this.key = key;
        this.keyId = keyId(key);
    }

    /** The encrypted body of an item and the nonce it was encrypted with. */
    public record Sealed(byte[] nonce, byte[] body) {
    }

    /** An item that does not decrypt with this key and its authenticated data: another key, or a changed body, nonce or authenticated data. */
    public static final class AuthenticationException extends Exception {
        AuthenticationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** An item whose body decrypts to a type that this node does not know, as from a newer version. */
    public static final class UnknownTypeException extends Exception {
        UnknownTypeException(String type) {
            super("unknown item type " + type);
        }
    }

    /**
     * Seals a payload into an item of a batch with this key's ID and the given header fields: the type and clear fields stay readable,
     * and the whole payload goes into the body, bound to them and to the header by the authenticated data (R-SPI-66, D-107).
     */
    public SwitchyardItem seal(int schemaVersion, String realm, String sourceVersion, SwitchyardPayload payload) {
        SwitchyardItem clear = SwitchyardItem.of(payload, null, null);
        byte[] plaintext;
        try {
            plaintext = PAYLOAD_WRITER.writeValueAsBytes(payload);
        } catch (IOException e) {
            throw new IllegalStateException("the payload cannot be serialized", e);
        }
        Sealed sealed = encrypt(plaintext, AssociatedData.of(schemaVersion, keyId, realm, sourceVersion, clear.type(), clear.clear()));
        return new SwitchyardItem(clear.type(), clear.clear(), sealed.nonce(), sealed.body());
    }

    /**
     * Opens an item of a batch: decrypts and authenticates its body, and checks that the payload has the item's type and clear fields (D-107).
     *
     * @throws AuthenticationException when the batch names another key, or the item does not authenticate or does not match its body
     * @throws UnknownTypeException    when the body authenticates but holds a type that this node does not know
     */
    public SwitchyardPayload open(SwitchyardBatch batch, SwitchyardItem item) throws AuthenticationException, UnknownTypeException {
        return open(batch.schemaVersion(), batch.keyId(), batch.realm(), batch.sourceVersion(), item);
    }

    /**
     * Opens an item that was sealed with these header fields, as an outbox entry keeps it (R-SPI-75), so the relay seals it again into the
     * batch it sends.
     */
    public SwitchyardPayload open(int schemaVersion, String itemKeyId, String realm, String sourceVersion, SwitchyardItem item)
            throws AuthenticationException, UnknownTypeException {
        if (!keyId.equals(itemKeyId)) {
            throw new AuthenticationException("the batch is encrypted with key " + itemKeyId + ", not with key " + keyId, null);
        }
        ClearFields clear = item.clear() == null ? ClearFields.NONE : item.clear();
        byte[] plaintext = decrypt(new Sealed(item.nonce(), item.body()),
                AssociatedData.of(schemaVersion, itemKeyId, realm, sourceVersion, item.type(), clear));
        SwitchyardPayload payload;
        try {
            payload = MAPPER.readValue(plaintext, SwitchyardPayload.class);
        } catch (InvalidTypeIdException e) {
            throw new UnknownTypeException(e.getTypeId());
        } catch (IOException e) {
            throw new AuthenticationException("the item's body is not a payload of the wire contract", null);
        }
        if (!Objects.equals(item.type(), SwitchyardItem.typeOf(payload)) || !clear.equals(ClearFields.of(payload))) {
            throw new AuthenticationException("the item's type or clear fields do not match its body", null);
        }
        return payload;
    }

    /**
     * Parses a base64-encoded key of {@value #KEY_BYTES} bytes.
     *
     * @throws IllegalArgumentException with a message that never contains the value
     */
    public static SecretKey parseKey(String base64) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("not base64");
        }
        if (bytes.length != KEY_BYTES) {
            throw new IllegalArgumentException("not a " + KEY_BYTES * 8 + "-bit key, but " + bytes.length * 8 + " bits");
        }
        return new SecretKeySpec(bytes, "AES");
    }

    /** The first 8 bytes of HMAC-SHA256 over a label with the key, as 16 lowercase hex characters (D-108). */
    public static String keyId(SecretKey key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getEncoded(), "HmacSHA256"));
            byte[] digest = mac.doFinal(KEY_ID_LABEL.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    public String keyId() {
        return keyId;
    }

    public Sealed encrypt(byte[] plaintext, byte[] associatedData) {
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(associatedData);
            return new Sealed(nonce, cipher.doFinal(plaintext));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES-GCM is not available", e);
        }
    }

    public byte[] decrypt(Sealed sealed, byte[] associatedData) throws AuthenticationException {
        if (sealed.nonce() == null || sealed.nonce().length != NONCE_BYTES || sealed.body() == null) {
            throw new AuthenticationException("the item has no " + NONCE_BYTES + "-byte nonce or no body", null);
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, sealed.nonce()));
            cipher.updateAAD(associatedData);
            return cipher.doFinal(sealed.body());
        } catch (AEADBadTagException e) {
            throw new AuthenticationException("the item does not authenticate with key " + keyId, e);
        } catch (GeneralSecurityException e) {
            throw new AuthenticationException("the item does not decrypt with key " + keyId + ": " + e.getClass().getSimpleName(), e);
        }
    }

    @Override
    public String toString() {
        return "ItemCipher[keyId=" + keyId + "]";
    }
}
