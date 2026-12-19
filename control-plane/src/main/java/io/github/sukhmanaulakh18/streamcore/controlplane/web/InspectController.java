package io.github.sukhmanaulakh18.streamcore.controlplane.web;

import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.ConsumerGroupService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.EventPage;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.GroupDetail;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.GroupSummary;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.TopicDetail;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.Dtos.TopicSummary;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.EventService;
import io.github.sukhmanaulakh18.streamcore.controlplane.inspect.TopicService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Read-only views of a registered cluster: topics, events and consumer groups. */
@RestController
@RequestMapping("/api/v1/workspaces/{ws}/clusters/{clusterId}")
public class InspectController {

    private final TopicService topics;
    private final EventService events;
    private final ConsumerGroupService groups;

    public InspectController(TopicService topics, EventService events, ConsumerGroupService groups) {
        this.topics = topics;
        this.events = events;
        this.groups = groups;
    }

    @GetMapping("/topics")
    public Paging.Page<TopicSummary> listTopics(
            @PathVariable String ws, @PathVariable String clusterId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Boolean includeInternal, @RequestParam(required = false) String q) {
        return topics.list(ws, clusterId, limit, cursor, includeInternal, q);
    }

    @GetMapping("/topics/{topic}")
    public TopicDetail getTopic(@PathVariable String ws, @PathVariable String clusterId, @PathVariable String topic) {
        return topics.get(ws, clusterId, topic);
    }

    @GetMapping("/topics/{topic}/events")
    public EventPage browseEvents(
            @PathVariable String ws, @PathVariable String clusterId, @PathVariable String topic,
            @RequestParam(required = false) Integer partition, @RequestParam(required = false) Long fromOffset,
            @RequestParam(required = false) Integer fromEnd, @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) String filter) {
        return events.browse(ws, clusterId, topic, partition, fromOffset, fromEnd, limit, filter);
    }

    @GetMapping("/consumer-groups")
    public Paging.Page<GroupSummary> listGroups(
            @PathVariable String ws, @PathVariable String clusterId,
            @RequestParam(required = false) Integer limit, @RequestParam(required = false) String cursor) {
        return groups.list(ws, clusterId, limit, cursor);
    }

    @GetMapping("/consumer-groups/{groupId}")
    public GroupDetail getGroup(@PathVariable String ws, @PathVariable String clusterId, @PathVariable String groupId) {
        return groups.get(ws, clusterId, groupId);
    }
}
