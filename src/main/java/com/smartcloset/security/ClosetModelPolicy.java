package com.smartcloset.security;

import com.smartcloset.image.ProcessingException;
import com.smartcloset.models.ModelCapability;
import com.smartcloset.models.ModelRegistry;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Invited users may select only the models the administrator routed: a capability's active and fallback models, or, before
 * any routing is set, the deployment-configured default models (the rule before model routing, design 模型调配 第六节).
 */
@Component
public class ClosetModelPolicy {
    private final ModelRegistry models;
    public ClosetModelPolicy(ModelRegistry models) { this.models = models; }
    public void checkGeneration(String provider, String model) {
        if (ClosetIdentity.username() == null || ClosetIdentity.administrator()) return;
        if (!models.userAllowed(ModelCapability.IMAGE, provider, model)) denied();
    }
    /** Service-to-service management may select only a registered image model, not an arbitrary upstream name. */
    public void checkConfiguredGeneration(String provider, String model) {
        if (provider == null || model == null) denied();
        boolean registered = models.entries(ModelCapability.IMAGE).stream()
                .anyMatch(e -> e.providerId().equals(provider) && e.model().equals(model) && e.enabled());
        if (!registered) denied();
    }
    public void checkRecognition(String provider, String model) {
        if (ClosetIdentity.username() == null || ClosetIdentity.administrator()) return;
        if (!models.userAllowed(ModelCapability.VISION, provider, model)) denied();
    }
    public List<com.smartcloset.generation.GenerationService.ModelInfo> generationModels(String provider, List<com.smartcloset.generation.GenerationService.ModelInfo> upstream) {
        if (ClosetIdentity.administrator()) return upstream;
        return allowed(ModelCapability.IMAGE, provider).stream().map(m -> new com.smartcloset.generation.GenerationService.ModelInfo(m, true)).toList();
    }
    public List<String> recognitionModels(String provider, List<String> upstream) {
        if (ClosetIdentity.administrator()) return upstream;
        return allowed(ModelCapability.VISION, provider);
    }
    private List<String> allowed(ModelCapability capability, String provider) {
        String id = models.canonical(capability, provider);
        var names = new LinkedHashSet<String>();
        for (var t : models.routed(capability)) if (t.providerId().equals(id)) names.add(t.model());
        if (!models.routing(capability).configured())
            models.entries(capability).stream().filter(e -> e.providerId().equals(id) && e.source() == com.smartcloset.models.ModelSource.CONFIG)
                    .findFirst().ifPresent(e -> names.add(e.model()));
        return List.copyOf(names);
    }
    private static void denied() {
        throw new ProcessingException(HttpStatus.FORBIDDEN, "MODEL_NOT_ALLOWED", "当前账号只能使用管理员许可的模型。");
    }
}
