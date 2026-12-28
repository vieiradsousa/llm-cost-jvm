/**
 * Micrometer counters and OpenTelemetry span attributes for {@code llmcost.core}. Both libraries are optional: only
 * the one whose package you use has to be present.
 */
@SuppressWarnings({"requires-automatic", "requires-transitive-automatic"})
module llmcost.micrometer {
    requires transitive llmcost.core;
    requires static transitive micrometer.core;
    requires static transitive io.opentelemetry.api;

    exports llmcost.micrometer;
    exports llmcost.otel;
}
