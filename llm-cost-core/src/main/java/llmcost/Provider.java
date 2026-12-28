package llmcost;

import java.util.List;
import java.util.regex.Pattern;

/** A provider. {@code modelMatch} and {@code providerMatch} may be null. */
record Provider(
        String id,
        Pattern apiPattern,
        MatchRule modelMatch,
        MatchRule providerMatch,
        List<String> fallbackProviders,
        List<Model> models) {
}
