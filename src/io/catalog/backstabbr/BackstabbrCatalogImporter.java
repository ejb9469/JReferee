package io.catalog.backstabbr;

import io.GameImporter;
import io.catalog.*;
import parsing.backstabbr.BackstabbrGameClient;

import java.io.IOException;
import java.net.URI;
import java.util.Objects;

/** Imports public Backstabbr source snapshots into the shared game catalog. */
public final class BackstabbrCatalogImporter implements GameImporter<String, CatalogGame> {

    private final GameCatalog catalog;
    private final BackstabbrGameClient client;

    public BackstabbrCatalogImporter(GameCatalog catalog, BackstabbrGameClient client) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.client = Objects.requireNonNull(client, "client");
    }

    @Override
    public CatalogGame importGame(String url) throws IOException, InterruptedException {
        var downloaded = client.downloadGamePage(url);
        URI canonical = downloaded.canonicalUri();
        String key = canonical.getPath().substring(canonical.getPath().lastIndexOf('/') + 1);
        return catalog.catalog(new GameSourceReference(GameSource.BACKSTABBR, key, canonical, URI.create(url)),
                downloaded.title(), null, downloaded.sourceJson(),
                SourceFingerprints.sha256Hex(downloaded.sourceJson()), downloaded.history().positions().size());
    }
}
