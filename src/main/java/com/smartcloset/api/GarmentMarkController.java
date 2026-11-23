package com.smartcloset.api;

import com.smartcloset.garment.GarmentMarkService;
import com.smartcloset.security.ClosetIdentity;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/garments")
public class GarmentMarkController {
    public record Items<T>(List<T> items) {}

    private final GarmentMarkService marks;

    public GarmentMarkController(GarmentMarkService marks) { this.marks = marks; }

    @GetMapping("/{id}/mark")
    public GarmentMarkService.Mark get(@PathVariable UUID id) {
        return marks.get(ClosetIdentity.username(), id);
    }

    @PutMapping("/{id}/mark")
    public GarmentMarkService.Mark replace(@PathVariable UUID id, @RequestBody JsonNode body) {
        return marks.replace(ClosetIdentity.username(), id, body);
    }

    @PutMapping("/{id}/hold")
    public GarmentMarkService.Mark updateHold(@PathVariable UUID id, @RequestBody JsonNode body) {
        return marks.updateHold(ClosetIdentity.username(), id, body);
    }

    @GetMapping("/marks")
    public Items<GarmentMarkService.GarmentTags> batch(@RequestParam(defaultValue = "") String ids) {
        return new Items<>(marks.batch(ClosetIdentity.username(), ids));
    }

    @GetMapping("/tags")
    public Items<GarmentMarkService.TagCount> tags() {
        return new Items<>(marks.tags(ClosetIdentity.username()));
    }
}
