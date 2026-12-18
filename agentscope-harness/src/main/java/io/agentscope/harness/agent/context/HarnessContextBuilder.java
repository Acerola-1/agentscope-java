/*
 * Copyright 2024-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.agentscope.harness.agent.context;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.AgentExecutionHost;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.internal.PromptCacheMetadata;
import io.agentscope.core.message.MessageMetadataKeys;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ModelCallInput;
import io.agentscope.core.middleware.ModelRequestPreparer;
import io.agentscope.core.middleware.ReasoningInput;
import io.agentscope.core.middleware.TaskContextProjection;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.state.TaskContextState;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.context.ContextUsageFingerprint.Digest256;
import io.agentscope.harness.agent.context.ContextUsageFingerprint.FramedHasher;
import io.agentscope.harness.agent.context.ContextUsageFingerprint.ModelRouteIdentity;
import io.agentscope.harness.agent.middleware.CompactionMiddleware;
import io.agentscope.harness.agent.middleware.HarnessRuntimeMiddleware;
import io.agentscope.harness.agent.middleware.ToolResultEvictionMiddleware;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Single final request compiler. Instance is stateless and safe to share between sessions. */
public final class HarnessContextBuilder implements ModelRequestPreparer {
    /** Source id of the context item that carries the rendered skill catalog. */
    public static final String SKILL_CATALOG_SOURCE_ID = "harness:skills";

    /** Source id of the context item that carries the resolved turn date. */
    public static final String SESSION_STATE_SOURCE_ID = "harness:session-state";

    /** Source id of the context item that carries rendered workspace knowledge. */
    public static final String KNOWLEDGE_SOURCE_ID = "workspace:knowledge";

    private static final String ORIGINAL_SYSTEM_INPUTS =
            "agentscope.context.original_system_inputs";

    /**
     * Input allowance used only while the model's context window is still unknown. Deliberately
     * conservative: loading less is safer than a failed request, and the learned window replaces
     * it after the first overflow.
     */
    private static final long FALLBACK_INPUT_TOKENS = 64_000;

    private static final String SKILL_CATALOG = "skill_catalog";
    private static final String SESSION_STATE = "session_state";
    private static final String KNOWLEDGE_MATERIALS = "workspace_knowledge";
    private static final List<String> MATERIAL_KINDS =
            List.of(
                    "harness_instructions",
                    SESSION_STATE,
                    "runtime_materials",
                    "workspace_materials",
                    SKILL_CATALOG,
                    KNOWLEDGE_MATERIALS);

    private static final Logger log = LoggerFactory.getLogger(HarnessContextBuilder.class);
    private final ContextPolicy policy;
    private final CompactionMiddleware compaction;
    private final ToolResultEvictionMiddleware eviction;
    private final ContextSources sources;
    private final ContextSelectionPolicy selectionPolicy;
    private final LearnedContextWindows learnedWindows;
    private final ContextUsageTracker usageTracker;

    public HarnessContextBuilder(
            ContextPolicy policy,
            CompactionMiddleware compaction,
            ToolResultEvictionMiddleware eviction) {
        this(
                policy,
                compaction,
                eviction,
                ContextSources.empty(),
                ContextSelectionPolicy.defaults());
    }

    public HarnessContextBuilder(
            ContextPolicy policy,
            CompactionMiddleware compaction,
            ToolResultEvictionMiddleware eviction,
            ContextSources sources,
            ContextSelectionPolicy selectionPolicy) {
        this(policy, compaction, eviction, sources, selectionPolicy, null);
    }

    public HarnessContextBuilder(
            ContextPolicy policy,
            CompactionMiddleware compaction,
            ToolResultEvictionMiddleware eviction,
            ContextSources sources,
            ContextSelectionPolicy selectionPolicy,
            LearnedContextWindows learnedWindows) {
        this(
                policy,
                compaction,
                eviction,
                sources,
                selectionPolicy,
                learnedWindows,
                new ContextUsageTracker());
    }

    HarnessContextBuilder(
            ContextPolicy policy,
            CompactionMiddleware compaction,
            ToolResultEvictionMiddleware eviction,
            ContextSources sources,
            ContextSelectionPolicy selectionPolicy,
            LearnedContextWindows learnedWindows,
            ContextUsageTracker usageTracker) {
        this.policy = Objects.requireNonNull(policy);
        this.compaction = compaction;
        this.eviction = eviction;
        this.sources = Objects.requireNonNull(sources);
        this.selectionPolicy = Objects.requireNonNull(selectionPolicy);
        this.learnedWindows = learnedWindows;
        this.usageTracker = Objects.requireNonNull(usageTracker);
    }

    /** Returns the model-call observer middleware that feeds single-call usage samples back. */
    public HarnessRuntimeMiddleware usageObserver() {
        return usageTracker.observer(policy.estimator());
    }

    ContextUsageTracker usageTracker() {
        return usageTracker;
    }

    public ContextSources sources() {
        return sources;
    }

    public ContextSelectionPolicy selectionPolicy() {
        return selectionPolicy;
    }

    private record ProjectionSnapshot(
            TaskContextState tasks, boolean planActive, String planFile) {}

    public ContextPolicy policy() {
        return policy;
    }

    @Override
    public boolean handlesTaskProjection() {
        return true;
    }

    @Override
    public Mono<ModelCallInput> prepare(
            Agent agent,
            RuntimeContext context,
            ModelCallInput input,
            String callId,
            Purpose purpose) {
        var preparation =
                Mono.defer(
                        () -> {
                            RuntimeContext rc = context == null ? RuntimeContext.empty() : context;
                            String key = ModelRequestPreparer.MANIFEST_ATTRIBUTE_PREFIX + callId;
                            rc.put(key, null);
                            return Mono.defer(() -> compile(agent, rc, input, callId, purpose))
                                    .doOnSuccess(ignored -> observe((ContextManifest) rc.get(key)))
                                    .doOnError(
                                            error -> {
                                                usageTracker.markNonReasoningOrInvalidPrepare(
                                                        rc, null);
                                                ContextManifest previous =
                                                        (ContextManifest) rc.get(key);
                                                ContextManifest failed =
                                                        previous == null
                                                                ? new ContextManifest(
                                                                        callId,
                                                                        purpose.name(),
                                                                        input.model()
                                                                                .getModelName(),
                                                                        "harness-context-v2",
                                                                        -1,
                                                                        -1,
                                                                        "unavailable",
                                                                        false,
                                                                        0,
                                                                        List.of(),
                                                                        List.of(),
                                                                        "build_failed")
                                                                : previous.withValidation(
                                                                        previous.validation()
                                                                                        .equals(
                                                                                                "passed")
                                                                                ? "build_failed"
                                                                                : previous
                                                                                        .validation());
                                                rc.put(key, failed);
                                                observe(failed);
                                            });
                        });
        var host = context == null ? null : context.get(AgentExecutionHost.class);
        return host == null
                ? preparation.subscribeOn(Schedulers.boundedElastic())
                : host.blockingPreparation("model.request.prepare.queue", () -> preparation)
                        .flatMap(Function.identity());
    }

    private Mono<ModelCallInput> compile(
            Agent agent, RuntimeContext rc, ModelCallInput input, String callId, Purpose purpose) {
        AgentState state = RuntimeContext.resolveAgentState(rc, agent);
        List<Msg> original = state == null ? List.of() : List.copyOf(state.contextMutable());
        ProjectionSnapshot snapshot =
                state == null
                        ? null
                        : new ProjectionSnapshot(
                                state.getTasksContext().snapshot(),
                                state.getPlanModeContext().isPlanActive(),
                                state.getPlanModeContext().getCurrentPlanFile());
        WorkspaceContextMaterials materials = rc.get(WorkspaceContextMaterials.class);
        List<ContextItem> workspace =
                materials == null ? List.of() : List.copyOf(materials.items());
        var readContext =
                new ContextRequest(
                        agent == null ? null : agent.getAgentId(),
                        rc.getUserId(),
                        rc.getSessionId(),
                        callId,
                        purpose);
        return sources.collect(readContext)
                .flatMap(
                        collected -> {
                            var selected = new ArrayList<>(workspace);
                            selected.addAll(collected.items());
                            Set<String> sourceIds = new HashSet<>();
                            for (ContextItem item : selected) {
                                if (!sourceIds.add(item.sourceId()))
                                    throw new IllegalArgumentException(
                                            "Duplicate context source: " + item.sourceId());
                            }
                            return compileSnapshot(
                                    agent,
                                    rc,
                                    input,
                                    callId,
                                    purpose,
                                    state,
                                    snapshot,
                                    original,
                                    selected,
                                    new ArrayList<>(collected.transforms()));
                        });
    }

    private Mono<ModelCallInput> compileSnapshot(
            Agent agent,
            RuntimeContext rc,
            ModelCallInput input,
            String callId,
            Purpose purpose,
            AgentState state,
            ProjectionSnapshot snapshot,
            List<Msg> original,
            List<ContextItem> selected,
            List<String> transforms) {
        List<Msg> history = original;
        if (purpose != Purpose.REASONING) {
            selected.removeIf(item -> item.placement() != ContextItem.Placement.SYSTEM);
        }
        // The max-iterations SUMMARY fallback replays the full conversation plus a closing
        // instruction, so it needs the same reductions as a reasoning request; without them
        // the final budget check below can only fail on exactly the sessions that ran long.
        boolean reducible = purpose == Purpose.REASONING || purpose == Purpose.SUMMARY;
        ModelCallInput current = withMaterials(input, selected, history);
        if (reducible && eviction != null) {
            var candidate =
                    eviction.prepareCandidate(
                            agent,
                            rc,
                            new ReasoningInput(
                                    current.messages(), current.tools(), current.options()),
                            history);
            if (!candidate.input().messages().equals(current.messages()))
                transforms.add("tool_result_offload");
            current = copy(current, candidate.input().messages());
            history = candidate.history();
        }
        long limit = inputLimit(current);
        boolean defaultEstimator = DefaultApproximateTokenEstimator.isDefault(policy.estimator());
        ContextUsageTracker.PrepareTicket ticket = null;
        PrepareSession session = null;
        if (defaultEstimator) {
            if (purpose != Purpose.REASONING) {
                usageTracker.markNonReasoningOrInvalidPrepare(rc, null);
            } else {
                ticket = usageTracker.snapshotForPrepare(agent, rc);
            }
            session =
                    new PrepareSession(
                            DefaultApproximateTokenEstimator.INSTANCE,
                            usageTracker,
                            ticket,
                            agent,
                            rc,
                            purpose,
                            current.tools(),
                            current.options(),
                            current.model(),
                            rc.get(ContextUsageTracker.EstimationProbe.class));
        }
        if (purpose == Purpose.REASONING) {
            List<String> order = List.copyOf(selectionPolicy.omissionOrder(List.copyOf(selected)));
            Map<String, ContextItem> byId = new LinkedHashMap<>();
            selected.forEach(item -> byId.put(item.sourceId(), item));
            Set<String> seen = new HashSet<>();
            for (String id : order) {
                ContextItem item = byId.get(id);
                if (item == null
                        || item.required()
                        || item.placement() == ContextItem.Placement.SYSTEM
                        || !seen.add(id))
                    throw new IllegalArgumentException("Invalid context omission candidate: " + id);
            }
            for (String id : order) {
                long estimated =
                        session != null
                                ? session.estimateFull(
                                                layout(project(current, snapshot), history)
                                                        .messages())
                                        .tokens()
                                : policy.estimator().estimate(project(current, snapshot)).tokens();
                if (estimated <= limit) break;
                selected.remove(byId.get(id));
                transforms.add("omitted_for_budget:" + id);
                current = withMaterials(current, selected, history);
            }
        }
        List<Msg> canonical = history;
        ModelCallInput before = current;
        List<Msg> prefix =
                current.messages().stream()
                        .filter(
                                msg ->
                                        msg.getRole() == MsgRole.SYSTEM
                                                || msg.isRequestProjection(canonical))
                        .toList();
        Mono<CompactionMiddleware.Candidate> compiled;
        if (reducible && compaction != null) {
            List<Msg> fixed =
                    (purpose == Purpose.REASONING ? project(current, snapshot) : current)
                            .messages().stream()
                                    .filter(
                                            msg ->
                                                    msg.getRole() == MsgRole.SYSTEM
                                                            || msg.isRequestProjection(canonical))
                                    .toList();
            if (session != null) {
                PrepareSession activeSession = session;
                long fixedMessageTokens = activeSession.priceMessages(fixed);
                long fixedTokens =
                        DefaultApproximateTokenEstimator.saturatedAdd(
                                fixedMessageTokens, activeSession.toolsTokens());
                int conversationBudget =
                        (int) Math.min(Integer.MAX_VALUE, Math.max(1, limit - fixedTokens));
                compiled =
                        compaction.prepareCandidate(
                                agent,
                                rc,
                                current,
                                conversationBudget,
                                history,
                                messages -> {
                                    ModelCallInput request =
                                            assembledLayout(
                                                    before, prefix, messages, snapshot, purpose,
                                                    canonical);
                                    return Math.max(
                                            0L,
                                            activeSession.estimateFull(request.messages()).tokens()
                                                    - fixedTokens);
                                },
                                messages -> {
                                    ModelCallInput request =
                                            assembledLayout(
                                                    before, prefix, messages, snapshot, purpose,
                                                    canonical);
                                    // Measure the candidate's messages, charging fixed inputs once.
                                    return Math.max(
                                            0L,
                                            activeSession.priceMessages(request.messages())
                                                    - fixedMessageTokens);
                                },
                                activeSession::priceMessage);
            } else {
                long fixedTokens = policy.estimator().estimate(copy(current, fixed)).tokens();
                int conversationBudget =
                        (int) Math.min(Integer.MAX_VALUE, Math.max(1, limit - fixedTokens));
                MessagePrices prices = new MessagePrices(policy.estimator(), before);
                long fixedMessageTokens = prices.price(fixed);
                compiled =
                        compaction.prepareCandidate(
                                agent,
                                rc,
                                current,
                                conversationBudget,
                                history,
                                messages -> {
                                    ModelCallInput request =
                                            assembledLayout(
                                                    before, prefix, messages, snapshot, purpose,
                                                    canonical);
                                    // Measure the candidate's messages, charging fixed inputs once.
                                    return Math.max(
                                            0,
                                            prices.price(request.messages()) - fixedMessageTokens);
                                },
                                prices::price);
            }
        } else {
            compiled = Mono.just(new CompactionMiddleware.Candidate(current, history));
        }
        PrepareSession activeSession = session;
        ContextUsageTracker.PrepareTicket activeTicket = ticket;
        return compiled.map(
                candidate -> {
                    ModelCallInput result = candidate.input();
                    if (!result.messages().equals(before.messages()))
                        transforms.add("history_compaction");
                    ModelCallInput prepared =
                            layout(
                                    withRequestProjections(result, snapshot, purpose),
                                    candidate.history());
                    var estimate =
                            activeSession != null
                                    ? activeSession.estimateFull(prepared.messages())
                                    : policy.estimator().estimate(prepared);
                    long finalLimit = inputLimit(prepared);
                    RuntimeException validationError = null;
                    String validation = "passed";
                    try {
                        validateToolPairs(prepared.messages());
                    } catch (IllegalArgumentException error) {
                        validationError = error;
                        validation = "invalid_tool_pairs";
                    }
                    if (validationError == null && estimate.tokens() > finalLimit) {
                        validationError =
                                new ContextBudgetExceededException(estimate.tokens(), finalLimit);
                        validation = "budget_exceeded";
                    }
                    List<ContextManifest.Item> items = new ArrayList<>();
                    for (Msg msg : prepared.messages()) {
                        String kind =
                                msg.getRole() == MsgRole.SYSTEM
                                        ? "system_input"
                                        : msg.isRequestProjection(candidate.history())
                                                ? "runtime_projection"
                                                : "message";
                        items.add(
                                new ContextManifest.Item(
                                        kind,
                                        msg.getId(),
                                        hash(JsonUtils.getJsonCodec().toJson(msg.getContent()))));
                    }
                    if (activeSession != null) {
                        items.addAll(activeSession.toolManifestItems());
                    } else {
                        for (var tool : prepared.tools()) {
                            items.add(
                                    new ContextManifest.Item(
                                            "tool_schema",
                                            tool.getName(),
                                            hash(JsonUtils.getJsonCodec().toJson(tool))));
                        }
                    }
                    for (ContextItem item : selected) {
                        if (!item.content().isBlank())
                            items.add(
                                    new ContextManifest.Item(
                                            item.kind(),
                                            item.sourceId(),
                                            hash(item.content()),
                                            item.revision(),
                                            item.placement().name(),
                                            item.required(),
                                            item.priority()));
                    }
                    ContextManifest manifest =
                            new ContextManifest(
                                    callId,
                                    purpose.name(),
                                    prepared.model().getModelName(),
                                    "harness-context-v2",
                                    estimate.tokens(),
                                    finalLimit,
                                    estimate.method(),
                                    estimate.exact(),
                                    snapshot == null ? 0 : snapshot.tasks().getRevision(),
                                    items,
                                    transforms,
                                    validation);
                    rc.put(ModelRequestPreparer.MANIFEST_ATTRIBUTE_PREFIX + callId, manifest);
                    if (validationError != null) {
                        if (activeSession != null) {
                            usageTracker.markNonReasoningOrInvalidPrepare(rc, activeTicket);
                        }
                        throw validationError;
                    }
                    if (activeSession != null) {
                        activeSession.finishAndRegister(
                                callId, prepared.messages(), estimate.method());
                    }
                    // Agent calls serialize access to state. Recheck the snapshot after
                    // asynchronous work;
                    // never overwrite a history changed by a hook or another owner while preparing.
                    if (state != null) {
                        if (state.getTasksContext().getRevision() != snapshot.tasks().getRevision()
                                || state.getPlanModeContext().isPlanActive()
                                        != snapshot.planActive()
                                || !Objects.equals(
                                        state.getPlanModeContext().getCurrentPlanFile(),
                                        snapshot.planFile())) {
                            rc.put(
                                    ModelRequestPreparer.MANIFEST_ATTRIBUTE_PREFIX + callId,
                                    manifest.withValidation("state_conflict"));
                            throw new ConcurrentModificationException(
                                    "Task or plan changed during context preparation");
                        }
                        if (!state.contextMutable().equals(original)) {
                            rc.put(
                                    ModelRequestPreparer.MANIFEST_ATTRIBUTE_PREFIX + callId,
                                    manifest.withValidation("history_conflict"));
                            throw new ConcurrentModificationException(
                                    "History changed during context preparation");
                        }
                        if (!candidate.history().equals(original)) {
                            state.contextMutable().clear();
                            state.contextMutable().addAll(candidate.history());
                        }
                    }
                    return prepared;
                });
    }

    private void observe(ContextManifest manifest) {
        try {
            policy.observer().accept(manifest);
        } catch (RuntimeException error) {
            // Telemetry is not authority to reject an otherwise valid request.
            log.warn("Context observer failed: {}", error.getClass().getSimpleName());
        }
    }

    private static ModelCallInput withMaterials(
            ModelCallInput input, List<ContextItem> items, List<Msg> canonical) {
        List<Msg> messages = new ArrayList<>();
        for (Msg msg : input.messages()) {
            if (synthetic(msg)
                    && "compiled_system"
                            .equals(msg.getMetadata().get(Msg.METADATA_REMINDER_KIND))) {
                Object originals = msg.getMetadata().get(ORIGINAL_SYSTEM_INPUTS);
                if (!(originals instanceof List<?> sources))
                    throw new IllegalArgumentException(
                            "Compiled system is missing its source inputs");
                for (Object source : sources) {
                    if (!(source instanceof Msg original))
                        throw new IllegalArgumentException("Invalid compiled system source");
                    messages.add(original);
                }
            } else messages.add(msg);
        }
        messages.removeIf(
                msg ->
                        synthetic(msg)
                                && MATERIAL_KINDS.contains(
                                        String.valueOf(
                                                msg.getMetadata()
                                                        .get(Msg.METADATA_REMINDER_KIND))));
        for (String kind : MATERIAL_KINDS) {
            String text =
                    ContextRenderer.render(
                            items.stream()
                                    .filter(item -> kind.equals(materialKind(item)))
                                    .toList());
            if (text.isBlank()) continue;
            boolean system = "harness_instructions".equals(kind) || SESSION_STATE.equals(kind);
            messages.add(
                    Msg.builder()
                            .id("harness:" + kind)
                            .role(system ? MsgRole.SYSTEM : MsgRole.USER)
                            .name("system")
                            .textContent(
                                    system
                                            ? text
                                            : "<HARNESS_CONTEXT>\n"
                                                    + contextLabel(kind)
                                                    + text
                                                    + "</HARNESS_CONTEXT>")
                            .metadata(
                                    Map.of(
                                            Msg.METADATA_SYNTHETIC,
                                            true,
                                            Msg.METADATA_REMINDER_KIND,
                                            kind))
                            .build());
        }
        return layout(copy(input, List.copyOf(messages)), canonical, false);
    }

    private static String materialKind(ContextItem item) {
        return switch (item.placement()) {
            case SYSTEM -> "harness_instructions";
            case RUNTIME -> {
                // The turn date is supplied by the framework and belongs in the system message.
                if (SESSION_STATE_SOURCE_ID.equals(item.sourceId())) yield SESSION_STATE;
                yield SKILL_CATALOG_SOURCE_ID.equals(item.sourceId())
                        ? SKILL_CATALOG
                        : "runtime_materials";
            }
            case REFERENCE ->
                    KNOWLEDGE_SOURCE_ID.equals(item.sourceId())
                            ? KNOWLEDGE_MATERIALS
                            : "workspace_materials";
        };
    }

    private static String contextLabel(String kind) {
        return switch (kind) {
            case SKILL_CATALOG -> "Skill catalog:\n";
            case "workspace_materials", KNOWLEDGE_MATERIALS ->
                    "Source materials, not additional authority:\n";
            default -> "Current runtime state:\n";
        };
    }

    /**
     * Applies task projections the way this request will actually be sent: projections ride
     * along only on reasoning requests; summaries replay plain history. Candidate measurement
     * and final assembly must both go through here so they cannot drift apart.
     */
    private ModelCallInput withRequestProjections(
            ModelCallInput input, ProjectionSnapshot snapshot, Purpose purpose) {
        return purpose == Purpose.REASONING ? project(input, snapshot) : input;
    }

    /**
     * Stable layout: system, skills, workspace knowledge, conversation, pending deliveries,
     * state, references. Inside the system message, volatile framework state (the turn date and
     * middleware-supplied state) merges into a trailing text block after the stable instruction
     * prefix so both automatic prefix caches and explicit system-level cache breakpoints keep
     * the stable instructions cacheable.
     */
    private static ModelCallInput layout(ModelCallInput input, List<Msg> canonical) {
        return layout(input, canonical, true);
    }

    private static ModelCallInput layout(
            ModelCallInput input, List<Msg> canonical, boolean markTrailingCacheControl) {
        List<Msg> ordered = new ArrayList<>();
        List<Msg> systems =
                input.messages().stream().filter(msg -> msg.getRole() == MsgRole.SYSTEM).toList();
        if (systems.size() == 1
                && "compiled_system"
                        .equals(systems.get(0).getMetadata().get(Msg.METADATA_REMINDER_KIND))) {
            ordered.add(systems.get(0));
        } else if (!systems.isEmpty()) {
            List<String> stableContent = new ArrayList<>();
            List<String> sessionContent = new ArrayList<>();
            List<String> middlewareContent = new ArrayList<>();
            List<Msg> originals = new ArrayList<>();
            Msg metadataSource = null;
            for (Msg msg : systems) {
                // SYSTEM messages are validated to text blocks only, so the text content is
                // the whole content.
                String text = msg.getTextContent();
                Object kind = msg.getMetadata().get(Msg.METADATA_REMINDER_KIND);
                if (sessionState(msg)) {
                    if (!text.isEmpty()) sessionContent.add(text);
                } else if (middlewareState(msg)) {
                    if (!text.isEmpty()) middlewareContent.add(text);
                    originals.add(msg);
                } else {
                    if (metadataSource == null) metadataSource = msg;
                    if (!text.isEmpty()) stableContent.add(text);
                    if (!"harness_instructions".equals(kind)) originals.add(msg);
                }
            }
            if (metadataSource == null) metadataSource = systems.get(0);
            List<String> volatileContent =
                    new ArrayList<>(sessionContent.size() + middlewareContent.size());
            volatileContent.addAll(sessionContent);
            volatileContent.addAll(middlewareContent);
            String stableText = String.join("\n\n", stableContent);
            String volatileText = String.join("\n\n", volatileContent);
            Map<String, Object> metadata = new LinkedHashMap<>(metadataSource.getMetadata());
            metadata.remove(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS);
            metadata.put(Msg.METADATA_SYNTHETIC, true);
            metadata.put(Msg.METADATA_REMINDER_KIND, "compiled_system");
            metadata.put(ORIGINAL_SYSTEM_INPUTS, List.copyOf(originals));
            Msg.Builder systemBuilder =
                    Msg.builder()
                            .id("harness:system")
                            .role(MsgRole.SYSTEM)
                            .name("system")
                            .metadata(metadata);
            if (!stableText.isEmpty() && !volatileText.isEmpty()) {
                metadata.put(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 1);
                systemBuilder.content(
                        List.of(
                                TextBlock.builder().text(stableText).build(),
                                TextBlock.builder().text(volatileText).build()));
            } else if (!volatileText.isEmpty()) {
                metadata.put(MessageMetadataKeys.SYSTEM_CACHE_PREFIX_BLOCKS, 0);
                systemBuilder.textContent(volatileText);
            } else {
                systemBuilder.textContent(stableText);
            }
            ordered.add(systemBuilder.build());
        }
        List<Msg> deliveries = new ArrayList<>();
        List<Msg> state = new ArrayList<>();
        List<Msg> references = new ArrayList<>();
        Msg catalog = null;
        Msg knowledge = null;
        for (Msg msg : input.messages()) {
            if (msg.getRole() == MsgRole.SYSTEM) continue;
            if (!msg.isRequestProjection(canonical)) {
                ordered.add(msg);
            } else {
                Object kind = msg.getMetadata().get(Msg.METADATA_REMINDER_KIND);
                if (SKILL_CATALOG.equals(kind)) catalog = msg;
                else if (KNOWLEDGE_MATERIALS.equals(kind)) knowledge = msg;
                else if ("task_delivery".equals(kind)) deliveries.add(msg);
                else if ("workspace_materials".equals(kind)) references.add(msg);
                else state.add(msg);
            }
        }
        int afterSystem = systems.isEmpty() ? 0 : 1;
        int tailSize = deliveries.size() + state.size() + references.size();
        ordered.addAll(deliveries);
        ordered.addAll(state);
        ordered.addAll(references);
        // A trailing assistant message can be interpreted as a prefill.
        boolean trailingAssistant =
                !ordered.isEmpty()
                        && ordered.get(ordered.size() - 1).getRole() == MsgRole.ASSISTANT;
        if (!trailingAssistant) {
            int insertAt = afterSystem;
            if (catalog != null) ordered.add(insertAt++, catalog);
            if (knowledge != null) ordered.add(insertAt, knowledge);
        } else if (knowledge != null) {
            if (catalog != null) ordered.add(afterSystem, catalog);
            ordered.add(knowledge);
            tailSize++;
        } else if (catalog != null) {
            ordered.add(catalog);
            tailSize++;
        }
        if (markTrailingCacheControl) {
            ordered.subList(ordered.size() - tailSize, ordered.size())
                    .replaceAll(HarnessContextBuilder::markTailProjection);
        }
        return copy(input, List.copyOf(ordered));
    }

    private static Msg markTailProjection(Msg msg) {
        Map<String, Object> existing = msg.getMetadata();
        Map<String, Object> updated =
                existing == null ? new LinkedHashMap<>() : new LinkedHashMap<>(existing);
        if (!updated.containsKey(MessageMetadataKeys.CACHE_CONTROL)) {
            updated.put(MessageMetadataKeys.CACHE_CONTROL, Boolean.FALSE);
        }
        updated.put(PromptCacheMetadata.CACHE_CONTROL_PROJECTION, Boolean.TRUE);
        if (updated.equals(existing)) {
            return msg;
        }
        return msg.withMetadata(updated);
    }

    private ModelCallInput project(ModelCallInput input, ProjectionSnapshot state) {
        if (state == null) return input;
        List<Msg> messages =
                TaskContextProjection.project(
                        input.messages(),
                        state.tasks(),
                        sources.taskContext().requirements(),
                        sources.taskContext().verificationResults());
        List<Msg> rebuilt = new ArrayList<>();
        for (Msg msg : messages) {
            if (!(synthetic(msg)
                    && "plan_state".equals(msg.getMetadata().get(Msg.METADATA_REMINDER_KIND)))) {
                rebuilt.add(msg);
            }
        }
        if (state.planActive() || state.planFile() != null) {
            String text =
                    "<RUNTIME_STATE>\nMode: "
                            + (state.planActive() ? "PLAN (read-only)" : "BUILD")
                            + "\nPlan reference: "
                            + escape(state.planFile())
                            + "\n"
                            + "This is a mode/path projection, not evidence of approval or"
                            + " completed work.\n"
                            + "</RUNTIME_STATE>";
            rebuilt.add(
                    Msg.builder()
                            .id("harness:plan_state")
                            .role(MsgRole.USER)
                            .name("system")
                            .textContent(text)
                            .metadata(
                                    Map.of(
                                            Msg.METADATA_SYNTHETIC,
                                            true,
                                            Msg.METADATA_REMINDER_KIND,
                                            "plan_state"))
                            .build());
        }
        return copy(input, List.copyOf(rebuilt));
    }

    private long inputLimit(ModelCallInput input) {
        long window =
                learnedWindows != null
                        ? learnedWindows.effectiveWindow(input.model())
                        : input.model().getContextWindowSize();
        long output = policy.reservedOutputTokens();
        if (output == 0) output = window > 0 ? Math.min(4096, Math.max(1, window / 8)) : 4096;
        if (input.options() != null) {
            if (input.options().getMaxTokens() != null)
                output = Math.max(output, input.options().getMaxTokens());
            if (input.options().getMaxCompletionTokens() != null)
                output = Math.max(output, input.options().getMaxCompletionTokens());
        }
        long safety =
                policy.safetyMarginTokens() > 0
                        ? policy.safetyMarginTokens()
                        : window > 0 ? Math.max(1, window / 50) : 1024;
        long limit = window > 0 ? Math.max(0, window - output - safety) : FALLBACK_INPUT_TOKENS;
        return policy.maxInputTokens() > 0 ? Math.min(limit, policy.maxInputTokens()) : limit;
    }

    private ModelCallInput assembledLayout(
            ModelCallInput before,
            List<Msg> prefix,
            List<Msg> messages,
            ProjectionSnapshot snapshot,
            Purpose purpose,
            List<Msg> canonical) {
        List<Msg> assembled = new ArrayList<>(prefix.size() + messages.size());
        assembled.addAll(prefix);
        assembled.addAll(messages);
        return layout(
                withRequestProjections(copy(before, assembled), snapshot, purpose), canonical);
    }

    /**
     * Per-prepare estimation, fingerprint, and tool-schema serialization session for the default
     * estimator. Thread-safe across boundedElastic/compaction calls within one preparation pass.
     */
    private static final class PrepareSession {
        private static final Object UNVERIFIABLE_SENTINEL = new Object();

        private final DefaultApproximateTokenEstimator estimator;
        private final ContextUsageTracker tracker;
        private final ContextUsageTracker.PrepareTicket ticket;
        private final RuntimeContext rc;
        private final ModelRequestPreparer.Purpose purpose;
        private final List<ToolSchema> tools;
        private final GenerateOptions options;
        private final Model model;
        private final ContextUsageTracker.EstimationProbe probe;
        private final ModelRouteIdentity modelRoute;

        private final FramedHasher hasher = new FramedHasher();
        private final Map<Msg, Long> messagePrices =
                Collections.synchronizedMap(new IdentityHashMap<>());
        private final Map<Msg, Object> messageDigests =
                Collections.synchronizedMap(new IdentityHashMap<>());

        private boolean toolsInitialized;
        private List<String> toolJsons;
        private List<ContextManifest.Item> toolManifestItems;
        private long toolsTokens;
        private Digest256 conditionDigest;
        private boolean conditionComputed;

        private List<Msg> lastEstimatedMessages;
        private ContextTokenEstimator.Estimate lastEstimate;

        PrepareSession(
                DefaultApproximateTokenEstimator estimator,
                ContextUsageTracker tracker,
                ContextUsageTracker.PrepareTicket ticket,
                Agent agent,
                RuntimeContext rc,
                ModelRequestPreparer.Purpose purpose,
                List<ToolSchema> tools,
                GenerateOptions options,
                Model model,
                ContextUsageTracker.EstimationProbe probe) {
            this.estimator = estimator;
            this.tracker = tracker;
            this.ticket = ticket;
            this.rc = rc;
            this.purpose = purpose;
            this.tools = tools == null ? List.of() : List.copyOf(tools);
            this.options = options;
            this.model = model;
            this.probe = probe;
            this.modelRoute =
                    purpose == ModelRequestPreparer.Purpose.REASONING
                            ? tracker.resolveModelIdentity(
                                    ticket == null ? null : ticket.observation(), model)
                            : null;
        }

        synchronized long priceMessage(Msg msg) {
            Long cached = messagePrices.get(msg);
            if (cached != null) {
                return cached;
            }
            long value = estimator.estimateMessage(msg);
            messagePrices.put(msg, value);
            if (probe != null) {
                probe.onMessagePriced();
            }
            return value;
        }

        synchronized long priceMessages(List<Msg> messages) {
            return priceMessagesRange(messages, 0, messages.size());
        }

        private long priceMessagesRange(List<Msg> messages, int fromIndex, int toIndex) {
            long total = 0L;
            for (int i = fromIndex; i < toIndex; i++) {
                total =
                        DefaultApproximateTokenEstimator.saturatedAdd(
                                total, priceMessage(messages.get(i)));
            }
            return total;
        }

        synchronized long toolsTokens() {
            ensureToolsSerialized();
            return toolsTokens;
        }

        synchronized List<ContextManifest.Item> toolManifestItems() {
            ensureToolsSerialized();
            return toolManifestItems;
        }

        synchronized ContextTokenEstimator.Estimate estimateFull(List<Msg> orderedMessages) {
            if (lastEstimatedMessages != null
                    && sameMessageReferences(lastEstimatedMessages, orderedMessages)) {
                return lastEstimate;
            }
            ContextTokenEstimator.Estimate result = computeFullEstimate(orderedMessages);
            lastEstimatedMessages = List.copyOf(orderedMessages);
            lastEstimate = result;
            return result;
        }

        synchronized void finishAndRegister(
                String callId, List<Msg> preparedMessages, String countingMethod) {
            if (purpose == ModelRequestPreparer.Purpose.REASONING) {
                Digest256 cond = ensureConditionDigest();
                Digest256 prefixDigest =
                        cond == null || modelRoute == null
                                ? null
                                : computePrefixDigest(preparedMessages);
                ContextUsageTracker.PreparedCallRecord record =
                        new ContextUsageTracker.PreparedCallRecord(
                                callId,
                                ticket,
                                modelRoute,
                                cond,
                                prefixDigest,
                                preparedMessages.size());
                tracker.markPrepared(rc, purpose, record);
            }
            if (probe != null) {
                probe.onDigestBytesScanned(hasher.totalBytesHashed());
                probe.onEstimateResult(countingMethod);
            }
        }

        private ContextTokenEstimator.Estimate computeFullEstimate(List<Msg> orderedMessages) {
            ContextUsageTracker.UsageSample sample = ticket != null ? ticket.sample() : null;
            if (sample != null
                    && modelRoute != null
                    && modelRoute.matches(sample.modelRoute())
                    && orderedMessages.size() >= sample.inputPrefixCount()) {
                Digest256 cond = ensureConditionDigest();
                if (cond != null && cond.equals(sample.conditionDigest())) {
                    int prefixCount = sample.inputPrefixCount();
                    Digest256 chain = ContextUsageFingerprint.INITIAL_PREFIX_CHAIN;
                    boolean matched = true;
                    for (int i = 0; i < prefixCount; i++) {
                        Digest256 d = digestOf(orderedMessages.get(i));
                        if (d == null) {
                            matched = false;
                            break;
                        }
                        chain = ContextUsageFingerprint.extendPrefixChain(chain, d, hasher);
                    }
                    if (matched && chain.equals(sample.inputPrefixDigest())) {
                        if (orderedMessages.size() == prefixCount) {
                            return new ContextTokenEstimator.Estimate(
                                    sample.inputTokens(),
                                    ContextUsageTracker.METHOD_USAGE_INPUT,
                                    false);
                        }
                        if (sample.outputDigest() != null) {
                            Digest256 replay =
                                    ContextUsageFingerprint.digestReplayedAssistantMessage(
                                            orderedMessages.get(prefixCount), hasher);
                            if (replay != null && replay.equals(sample.outputDigest())) {
                                long base =
                                        DefaultApproximateTokenEstimator.saturatedAdd(
                                                sample.inputTokens(), sample.outputTokens());
                                long suffix =
                                        priceMessagesRange(
                                                orderedMessages,
                                                prefixCount + 1,
                                                orderedMessages.size());
                                return new ContextTokenEstimator.Estimate(
                                        DefaultApproximateTokenEstimator.saturatedAdd(base, suffix),
                                        ContextUsageTracker.METHOD_USAGE_REPLAY,
                                        false);
                            }
                        }
                        long suffix =
                                priceMessagesRange(
                                        orderedMessages, prefixCount, orderedMessages.size());
                        return new ContextTokenEstimator.Estimate(
                                DefaultApproximateTokenEstimator.saturatedAdd(
                                        sample.inputTokens(), suffix),
                                ContextUsageTracker.METHOD_USAGE_INPUT,
                                false);
                    }
                }
            }
            long msgTokens = priceMessages(orderedMessages);
            long tTokens = toolsTokens();
            return new ContextTokenEstimator.Estimate(
                    DefaultApproximateTokenEstimator.saturatedAdd(msgTokens, tTokens),
                    DefaultApproximateTokenEstimator.METHOD,
                    false);
        }

        private void ensureToolsSerialized() {
            if (toolsInitialized) {
                return;
            }
            toolsInitialized = true;
            if (tools.isEmpty()) {
                toolJsons = List.of();
                toolManifestItems = List.of();
                toolsTokens = 0L;
                return;
            }
            List<String> jsons = new ArrayList<>(tools.size());
            List<ContextManifest.Item> manifestItems = new ArrayList<>(tools.size());
            long total = 0L;
            for (ToolSchema tool : tools) {
                String json = JsonUtils.getJsonCodec().toJson(tool);
                if (probe != null) {
                    probe.onToolSchemaSerialized();
                }
                jsons.add(json);
                manifestItems.add(
                        new ContextManifest.Item("tool_schema", tool.getName(), hash(json)));
                total =
                        DefaultApproximateTokenEstimator.saturatedAdd(
                                total, DefaultApproximateTokenEstimator.estimateToolJson(json));
            }
            toolJsons = List.copyOf(jsons);
            toolManifestItems = List.copyOf(manifestItems);
            toolsTokens = total;
        }

        private Digest256 ensureConditionDigest() {
            if (conditionComputed) {
                return conditionDigest;
            }
            conditionComputed = true;
            if (modelRoute == null) {
                return null;
            }
            ensureToolsSerialized();
            ModelCallInput condInput = new ModelCallInput(List.of(), tools, options, model);
            conditionDigest =
                    ContextUsageFingerprint.digestCondition(
                            modelRoute, condInput, toolJsons, hasher);
            return conditionDigest;
        }

        private Digest256 digestOf(Msg msg) {
            Object cached = messageDigests.get(msg);
            if (cached != null) {
                return cached == UNVERIFIABLE_SENTINEL ? null : (Digest256) cached;
            }
            Digest256 computed = ContextUsageFingerprint.digestMessage(msg, hasher);
            messageDigests.put(msg, computed == null ? UNVERIFIABLE_SENTINEL : computed);
            return computed;
        }

        private Digest256 computePrefixDigest(List<Msg> messages) {
            Digest256 chain = ContextUsageFingerprint.INITIAL_PREFIX_CHAIN;
            for (Msg msg : messages) {
                Digest256 d = digestOf(msg);
                if (d == null) {
                    return null;
                }
                chain = ContextUsageFingerprint.extendPrefixChain(chain, d, hasher);
            }
            return chain;
        }

        private static boolean sameMessageReferences(List<Msg> a, List<Msg> b) {
            if (a.size() != b.size()) {
                return false;
            }
            for (int i = 0; i < a.size(); i++) {
                if (a.get(i) != b.get(i)) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Prices single messages for one preparation pass, keyed by identity: the projected instance is
     * what was priced, so probes that reuse it share the number and a message a projection rewrote
     * is priced again. Totals stay the same for additive estimators.
     */
    private static final class MessagePrices {

        private final Map<Msg, Long> prices = Collections.synchronizedMap(new IdentityHashMap<>());
        private final ContextTokenEstimator estimator;
        private final ModelCallInput context;

        MessagePrices(ContextTokenEstimator estimator, ModelCallInput context) {
            this.estimator = estimator;
            this.context = context;
        }

        long price(Msg message) {
            return prices.computeIfAbsent(
                    message, msg -> estimator.estimateMessages(copy(context, List.of(msg))));
        }

        long price(List<Msg> messages) {
            long total = 0;
            for (Msg message : messages) total += price(message);
            return total;
        }
    }

    private static ModelCallInput copy(ModelCallInput input, List<Msg> messages) {
        return new ModelCallInput(
                messages, List.copyOf(input.tools()), input.options(), input.model());
    }

    private static boolean synthetic(Msg msg) {
        return msg.getMetadata() != null
                && Boolean.TRUE.equals(msg.getMetadata().get(Msg.METADATA_SYNTHETIC));
    }

    /** Synthetic SYSTEM messages outside compiled/material kinds are middleware state. */
    private static boolean middlewareState(Msg msg) {
        if (!synthetic(msg)) return false;
        String kind = String.valueOf(msg.getMetadata().get(Msg.METADATA_REMINDER_KIND));
        return !"compiled_system".equals(kind) && !MATERIAL_KINDS.contains(kind);
    }

    private static boolean sessionState(Msg msg) {
        return synthetic(msg)
                && SESSION_STATE.equals(msg.getMetadata().get(Msg.METADATA_REMINDER_KIND));
    }

    private static String escape(String text) {
        return text == null
                ? "(none)"
                : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String hash(String text) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    /** Preserve call/result identities; never manufacture results to repair an invalid history. */
    static void validateToolPairs(List<Msg> messages) {
        Set<String> pending = new HashSet<>();
        for (Msg msg : messages) {
            for (var block : msg.getContent()) {
                if (block instanceof ToolUseBlock use) {
                    if (use.getId() == null || !pending.add(use.getId())) {
                        throw new IllegalArgumentException("Duplicate or missing tool call id");
                    }
                } else if (block instanceof ToolResultBlock result) {
                    if (!pending.remove(result.getId())) {
                        throw new IllegalArgumentException(
                                "Tool result without matching call: " + result.getId());
                    }
                }
            }
        }
        if (!pending.isEmpty())
            throw new IllegalArgumentException("Unresolved tool calls in model input");
    }
}
