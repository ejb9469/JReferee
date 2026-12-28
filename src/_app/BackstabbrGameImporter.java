package _app;

import io.GameImporter;
import io.catalog.CatalogGame;
import io.catalog.GameCatalog;
import io.catalog.backstabbr.BackstabbrCatalogImporter;
import io.persistence.SQLiteCatalogStore;
import parsing.backstabbr.BackstabbrGameClient;

import java.net.URI;
import java.nio.file.Path;

/** Imports one public Backstabbr game for catalog browsing. */
public final class BackstabbrGameImporter {

    private BackstabbrGameImporter() { }

    public static void main(String[] args) throws Exception {
        String usage = "Usage: BackstabbrGameImporter <game-url> [database-path]";
        if (args.length == 1 && args[0].equals("--help")) {
            System.out.println(usage);
            return;
        }
        if (args.length < 1 || args.length > 2)
            throw new IllegalArgumentException(usage);
        BackstabbrGameClient.canonicalUri(URI.create(args[0]));
        Path database = (args.length == 2 ? Path.of(args[1])
                : Path.of("data", "backstabbr-catalog.sqlite")).toAbsolutePath().normalize();
        try (BackstabbrGameClient client = new BackstabbrGameClient();
             GameCatalog catalog = new GameCatalog(new SQLiteCatalogStore(database))) {
            GameImporter<String, CatalogGame> importer = new BackstabbrCatalogImporter(catalog, client);
            CatalogGame imported = importer.importGame(args[0]);
            System.out.printf("Imported Backstabbr game %s: %d seasons%nDatabase: %s%n",
                    imported.source().externalKey(), imported.sourcePhaseCount(), database);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw exception;
        }
    }
    
}