package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.auth.Role;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.MinRole;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceContext;
import io.github.sukhmanaulakh18.streamcore.controlplane.workspace.WorkspaceSettingsService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.ConsumerGroupService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.DlqList;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.EventPage;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.GroupDetail;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.GroupSummary;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.TopicDetail;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.TopicSettings;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.TopicSummary;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.EventService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.TopicCreationService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.TopicService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.TopicSettingsService;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** A registered cluster's topics, events and consumer groups: read-only views, and creating a topic (ADR-0032). */
@RestController
@RequestMapping("/api/v1/workspaces/{ws}/clusters/{clusterId}")
public class InspectController {

    private final TopicService topics;
    private final EventService events;
    private final ConsumerGroupService groups;
    private final TopicSettingsService settings;
    private final WorkspaceSettingsService guardrails;
    private final TopicCreationService creation;

    public InspectController(TopicCreationService creation, TopicService topics, EventService events, ConsumerGroupService groups,
            TopicSettingsService settings, WorkspaceSettingsService guardrails) {
        this.settings = settings;
        this.guardrails = guardrails;
        this.creation = creation;
        this.topics = topics;
        this.events = events;
        this.groups = groups;
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/topics")
    public Paging.Page<TopicSummary> listTopics(
            WorkspaceContext ctx, @PathVariable String clusterId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Boolean includeInternal, @RequestParam(required = false) String q) {
        return topics.list(ctx.id(), clusterId, limit, cursor, includeInternal, q);
    }

    @MinRole(Role.OPERATOR)
    @PostMapping("/topics")
    public ResponseEntity<TopicSummary> createTopic(WorkspaceContext ctx, @PathVariable String clusterId,
            @RequestBody TopicCreationService.Request body) {
        TopicSummary created = creation.create(ctx, clusterId, body);
        return ResponseEntity.created(URI.create("/api/v1/workspaces/" + ctx.slug() + "/clusters/" + clusterId
                + "/topics/" + created.name())).body(created);
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/topics/{topic}")
    public TopicDetail getTopic(WorkspaceContext ctx, @PathVariable String clusterId, @PathVariable String topic) {
        return topics.get(ctx.id(), clusterId, topic);
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/topics/{topic}/events")
    public EventPage browseEvents(
            WorkspaceContext ctx, @PathVariable String clusterId, @PathVariable String topic,
            @RequestParam(required = false) Integer partition, @RequestParam(required = false) Long fromOffset,
            @RequestParam(required = false) Integer fromEnd, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String filter) {
        return events.browse(ctx.id(), clusterId, topic, partition, fromOffset, fromEnd, limit, filter,
                guardrails.payloadsVisible(ctx));
    }

    @MinRole(Role.ADMIN)
    @PutMapping("/topics/{topic}/settings")
    public TopicSettings putTopicSettings(
            WorkspaceContext ctx, @PathVariable String clusterId, @PathVariable String topic, @RequestBody JsonNode body) {
        return new TopicSettings(settings.put(ctx.id(), clusterId, topic, body));
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/dlqs")
    public DlqList listDlqs(WorkspaceContext ctx, @PathVariable String clusterId) {
        return new DlqList(settings.dlqs(ctx.id(), clusterId));
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/consumer-groups")
    public Paging.Page<GroupSummary> listGroups(
            WorkspaceContext ctx, @PathVariable String clusterId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        return groups.list(ctx.id(), clusterId, limit, cursor);
    }

    @MinRole(Role.VIEWER)
    @GetMapping("/consumer-groups/{groupId}")
    public GroupDetail getGroup(WorkspaceContext ctx, @PathVariable String clusterId, @PathVariable String groupId) {
        return groups.get(ctx.id(), clusterId, groupId);
    }
}
