package llmcost;

import java.util.List;
import java.util.regex.Pattern;

/** A boolean rule over a lower-cased model or provider reference. Literals are lower-cased when parsed. */
sealed interface MatchRule {

    boolean matches(String ref);

    record StartsWith(String literal) implements MatchRule {
        @Override
        public boolean matches(String ref) {
            return ref.startsWith(literal);
        }
    }

    record EndsWith(String literal) implements MatchRule {
        @Override
        public boolean matches(String ref) {
            return ref.endsWith(literal);
        }
    }

    record Contains(String literal) implements MatchRule {
        @Override
        public boolean matches(String ref) {
            return ref.contains(literal);
        }
    }

    record Equal(String literal) implements MatchRule {
        @Override
        public boolean matches(String ref) {
            return ref.equals(literal);
        }
    }

    /** Matches anywhere in the reference, like Python's {@code re.search}. */
    record Regex(Pattern pattern) implements MatchRule {
        @Override
        public boolean matches(String ref) {
            return pattern.matcher(ref).find();
        }
    }

    record Or(List<MatchRule> rules) implements MatchRule {
        @Override
        public boolean matches(String ref) {
            return rules.stream().anyMatch(rule -> rule.matches(ref));
        }
    }

    record And(List<MatchRule> rules) implements MatchRule {
        @Override
        public boolean matches(String ref) {
            return rules.stream().allMatch(rule -> rule.matches(ref));
        }
    }
}
