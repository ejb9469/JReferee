package io.catalog;

import io.Fingerprints;
import java.util.Objects;


/**
 * Cryptographic fingerprints for persisted source payloads.
 */
public final class SourceFingerprints {


    private SourceFingerprints() {  }


    public static String sha256Hex(String source) {

        Objects.requireNonNull(source, "source");

        return Fingerprints.sha256Hex(source);

    }


}
