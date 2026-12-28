package llmcost;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Collectors;

/**
 * An immutable set of prices. Either the snapshot bundled in this jar, or a newer genai-prices file that you
 * obtained yourself. This class never opens a network connection.
 */
public final class PriceCatalog {
    private static final int MAX_BYTES = 64 * 1024 * 1024;

    final UnitRegistry units;
    private final List<Provider> providers;
    private final Map<String, Provider> providersById;
    private final String version;

    private PriceCatalog(CatalogParser.Parsed parsed, String version) {
        this.units = parsed.units();
        this.providers = parsed.providers();
        this.providersById = providers.stream().collect(Collectors.toMap(Provider::id, p -> p, (first, dup) -> first));
        this.version = version;
    }

    /**
     * Returns the snapshot bundled in this jar. It is parsed once, on first use.
     *
     * @return the bundled catalog, whose version is {@code genai-prices@<commit>}
     */
    public static PriceCatalog bundled() {
        return Bundled.CATALOG;
    }

    /**
     * Loads a genai-prices data file: upstream's v3 object, or its v1/v2 provider array, which uses the bundled
     * unit definitions.
     *
     * @param file the JSON file
     * @return the catalog, whose version is {@code sha256:<digest of the file>}
     * @throws IOException if the file cannot be read
     * @throws PriceDataException if the content is malformed
     */
    public static PriceCatalog load(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return load(in);
        }
    }

    /**
     * Loads a genai-prices data file from a stream, which is read to the end but not closed.
     *
     * @param in the JSON document, at most 64 MiB
     * @return the catalog, whose version is {@code sha256:<digest of the content>}
     * @throws IOException if the stream cannot be read
     * @throws PriceDataException if the content is malformed or too large
     * @see #load(Path)
     */
    public static PriceCatalog load(InputStream in) throws IOException {
        byte[] json = in.readNBytes(MAX_BYTES + 1);
        if (json.length > MAX_BYTES) {
            throw new PriceDataException("Price data is larger than " + MAX_BYTES + " bytes");
        }
        return new PriceCatalog(CatalogParser.parse(json, () -> bundled().units), "sha256:" + sha256(json));
    }

    /**
     * Identifies the price data, for audit trails.
     *
     * @return {@code genai-prices@<commit>} for the bundled snapshot, otherwise {@code sha256:<digest>}
     */
    public String version() {
        return version;
    }

    static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Exact id first, then each provider's match rule in file order. */
    Optional<Provider> findProviderById(String providerId) {
        String normalized = CatalogParser.lower(providerId).strip();
        Provider exact = providersById.get(normalized);
        if (exact != null) {
            return Optional.of(exact);
        }
        return providers.stream()
                .filter(p -> p.providerMatch() != null && p.providerMatch().matches(normalized))
                .findFirst();
    }

    /** Matches the URL prefix, like Python's {@code re.match}. */
    Optional<Provider> findProviderByUrl(String url) {
        return providers.stream().filter(p -> p.apiPattern().matcher(url).lookingAt()).findFirst();
    }

    Optional<Provider> findProviderByModel(String modelRef) {
        return providers.stream()
                .filter(p -> p.modelMatch() != null && p.modelMatch().matches(modelRef))
                .findFirst();
    }

    /** A matched model and the provider whose list it came from. */
    record Match(Provider owner, Model model) {
    }

    /** The provider's own models first, then one step of fallback providers. */
    Optional<Match> findModel(Provider provider, String modelRef) {
        Optional<Match> own = findOwnModel(provider, modelRef);
        if (own.isPresent()) {
            return own;
        }
        return provider.fallbackProviders().stream()
                .map(providersById::get)
                .filter(fallback -> fallback != null)
                .flatMap(fallback -> findOwnModel(fallback, modelRef).stream())
                .findFirst();
    }

    private static Optional<Match> findOwnModel(Provider provider, String modelRef) {
        return provider.models().stream()
                .filter(model -> model.match().matches(modelRef))
                .findFirst()
                .map(model -> new Match(provider, model));
    }

    private static final class Bundled {
        static final PriceCatalog CATALOG = read();

        private static PriceCatalog read() {
            Properties snapshot = new Properties();
            try {
                snapshot.load(new ByteArrayInputStream(resource("snapshot.properties")));
                return new PriceCatalog(
                        CatalogParser.parse(resource("prices.json"), () -> {
                            throw new PriceDataException("Bundled price data has no units");
                        }),
                        "genai-prices@" + snapshot.getProperty("commit"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private static byte[] resource(String name) throws IOException {
            try (InputStream in = PriceCatalog.class.getResourceAsStream(name)) {
                if (in == null) {
                    throw new IOException("Missing resource " + name);
                }
                return in.readAllBytes();
            }
        }
    }
}
