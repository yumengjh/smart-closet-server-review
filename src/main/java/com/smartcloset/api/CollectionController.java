package com.smartcloset.api;

import com.smartcloset.collection.CollectionService;
import com.smartcloset.security.ClosetIdentity;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/collections")
public class CollectionController {
    public record CreateCollection(String name) {}
    public record UpdateCollection(String name, Integer sortOrder) {}
    public record AddItem(String kind, UUID refId) {}

    private final CollectionService collections;

    public CollectionController(CollectionService collections) {
        this.collections = collections;
    }

    @GetMapping
    public CollectionService.Listing list() {
        return collections.list(ClosetIdentity.username());
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CollectionService.View create(@RequestBody CreateCollection request) {
        return collections.create(ClosetIdentity.username(), request.name());
    }

    @PatchMapping("/{id}")
    public CollectionService.View update(@PathVariable UUID id, @RequestBody UpdateCollection request) {
        return collections.update(ClosetIdentity.username(), id, request.name(), request.sortOrder());
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable UUID id) {
        collections.delete(ClosetIdentity.username(), id);
    }

    @PutMapping("/{id}/items")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void addItem(@PathVariable UUID id, @RequestBody AddItem request) {
        collections.addItem(ClosetIdentity.username(), id, request.kind(), request.refId());
    }

    public record ItemBatch(java.util.List<CollectionService.ItemRef> items) {}

    @PostMapping("/{id}/items/batch")
    public org.springframework.http.ResponseEntity<Void> addItems(@PathVariable UUID id, @RequestBody ItemBatch batch) {
        collections.addItems(ClosetIdentity.username(), id, batch == null ? null : batch.items());
        return org.springframework.http.ResponseEntity.noContent().build();
    }

    @PostMapping("/{id}/items/remove")
    public org.springframework.http.ResponseEntity<Void> removeItems(@PathVariable UUID id, @RequestBody ItemBatch batch) {
        collections.removeItems(ClosetIdentity.username(), id, batch == null ? null : batch.items());
        return org.springframework.http.ResponseEntity.noContent().build();
    }

    @DeleteMapping("/{id}/items/{kind}/{refId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeItem(@PathVariable UUID id, @PathVariable String kind, @PathVariable UUID refId) {
        collections.removeItem(ClosetIdentity.username(), id, kind, refId);
    }
}
