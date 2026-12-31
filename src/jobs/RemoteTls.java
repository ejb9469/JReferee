package jobs;

import javax.net.ssl.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;

/** Loads a node identity and dedicated peer trust store without command-line passwords. */
public final class RemoteTls {

    private RemoteTls() { }

    public static SSLContext fromEnvironment() throws IOException, GeneralSecurityException {
        return load(Path.of(required("JREFEREE_TLS_KEYSTORE")),
                required("JREFEREE_TLS_KEYSTORE_PASSWORD").toCharArray(),
                Path.of(required("JREFEREE_TLS_TRUSTSTORE")),
                required("JREFEREE_TLS_TRUSTSTORE_PASSWORD").toCharArray());
    }

    static SSLContext load(Path identity, char[] keyPassword, Path peers, char[] trustPassword)
            throws IOException, GeneralSecurityException {
        try {
            KeyStore keys = read(identity, keyPassword);
            KeyStore trust = read(peers, trustPassword);
            KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(keys, keyPassword);
            TrustManagerFactory trusted = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trusted.init(trust);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), trusted.getTrustManagers(), null);
            return context;
        } finally {
            Arrays.fill(keyPassword, '\0');
            Arrays.fill(trustPassword, '\0');
        }
    }

    private static KeyStore read(Path path, char[] password) throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(path)) {
            store.load(input, password);
        }
        return store;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank())
            throw new IllegalArgumentException("Set " + name);
        return value;
    }

}