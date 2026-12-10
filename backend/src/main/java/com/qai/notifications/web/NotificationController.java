package com.qai.notifications.web;

import com.qai.notifications.NotificationService;
import com.qai.notifications.NotificationService.Channel;
import com.qai.notifications.NotificationService.ChannelCreated;
import com.qai.notifications.NotificationService.ChannelInput;
import com.qai.notifications.NotificationService.Delivery;
import com.qai.notifications.NotificationService.Inbox;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Notification channels (signed webhooks), deliveries (with dead-letter replay) and the in-app inbox. */
@RestController
@Tag(name = "Notifications")
public class NotificationController {

    private static final String BASE = "/api/v1/projects/{projectId}/notifications";

    private final NotificationService notifications;

    public NotificationController(NotificationService notifications) {
        this.notifications = notifications;
    }

    @GetMapping(BASE + "/channels")
    public List<Channel> channels(@PathVariable UUID projectId) {
        return notifications.channels(projectId);
    }

    @PostMapping(BASE + "/channels")
    @Operation(summary = "Create a webhook channel; the signing secret is returned once")
    public ResponseEntity<ChannelCreated> create(@PathVariable UUID projectId, @RequestBody ChannelInput in) {
        return ResponseEntity.status(201).body(notifications.create(projectId, in));
    }

    @PutMapping(BASE + "/channels/{channelId}")
    public Channel update(@PathVariable UUID projectId, @PathVariable UUID channelId, @RequestBody ChannelInput in) {
        return notifications.update(projectId, channelId, in);
    }

    @DeleteMapping(BASE + "/channels/{channelId}")
    public ResponseEntity<Void> delete(@PathVariable UUID projectId, @PathVariable UUID channelId) {
        notifications.delete(projectId, channelId);
        return ResponseEntity.noContent().build();
    }

    @PostMapping(BASE + "/channels/{channelId}/rotate-secret")
    @Operation(summary = "Replace the signing secret (returned once)")
    public ChannelCreated rotate(@PathVariable UUID projectId, @PathVariable UUID channelId) {
        return notifications.rotateSecret(projectId, channelId);
    }

    @PostMapping(BASE + "/channels/{channelId}/test")
    @Operation(summary = "Queue a signed TEST delivery")
    public ResponseEntity<Delivery> test(@PathVariable UUID projectId, @PathVariable UUID channelId) {
        return ResponseEntity.status(202).body(notifications.test(projectId, channelId));
    }

    @GetMapping(BASE + "/deliveries")
    public List<Delivery> deliveries(
        @PathVariable UUID projectId,
        @RequestParam(required = false) UUID channelId,
        @RequestParam(required = false) String state,
        @RequestParam(required = false, defaultValue = "50") int limit
    ) {
        return notifications.deliveries(projectId, channelId, state, limit);
    }

    @PostMapping(BASE + "/deliveries/{deliveryId}/retry")
    @Operation(summary = "Replay a dead-lettered delivery")
    public Delivery retry(@PathVariable UUID projectId, @PathVariable UUID deliveryId) {
        return notifications.retry(projectId, deliveryId);
    }

    @GetMapping(BASE + "/inbox")
    public Inbox inbox(@PathVariable UUID projectId, @RequestParam(required = false, defaultValue = "50") int limit) {
        return notifications.inbox(projectId, limit);
    }

    @PostMapping(BASE + "/inbox/read")
    @Operation(summary = "Mark notifications up to a sequence number as read")
    public Inbox read(@PathVariable UUID projectId, @RequestBody Map<String, Long> body) {
        Long upTo = body == null ? null : body.get("upTo");
        return notifications.markRead(projectId, upTo == null ? Long.MAX_VALUE : upTo);
    }
}
