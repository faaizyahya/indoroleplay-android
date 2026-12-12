package host.runtimebridge;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/** Runtime-neutral declaration of supported features, not proof of gameplay. */
public record RuntimeCapabilities(Set<Feature> features, String runtimeVersion) {
    public enum Feature {
        RENDERING, MOVEMENT_INPUT, CAMERA_LOOK_INPUT, SPRINT, JUMP,
        INTERACTION, VEHICLE_ENTER, VEHICLE_EXIT, RESOURCE_LOADING
    }

    public RuntimeCapabilities {
        Objects.requireNonNull(features, "features");
        EnumSet<Feature> copy = features.isEmpty() ? EnumSet.noneOf(Feature.class) : EnumSet.copyOf(features);
        runtimeVersion = RuntimePayloadSanitizer.version(runtimeVersion);
        features = Collections.unmodifiableSet(copy);
    }

    public boolean supports(Set<Feature> required) {
        return features.containsAll(required);
    }

    public static RuntimeCapabilities of(String version, Feature... features) {
        EnumSet<Feature> set = EnumSet.noneOf(Feature.class);
        Collections.addAll(set, features);
        return new RuntimeCapabilities(set, version);
    }
}
