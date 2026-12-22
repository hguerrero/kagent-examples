package dev.kagent.examples.quarkus.kagent;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import dev.kagent.examples.quarkus.kagent.proto.TaskStoreServiceCreateTaskRequest;
import dev.kagent.examples.quarkus.kagent.proto.TaskStoreServiceGetTaskRequest;
import dev.kagent.examples.quarkus.kagent.proto.TaskStoreServiceSettleTaskRequest;
import dev.kagent.examples.quarkus.kagent.proto.TaskStoreServiceUpdateTaskRequest;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import jakarta.annotation.Priority;
import jakarta.enterprise.inject.Alternative;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import org.a2aproject.sdk.grpc.utils.ProtoUtils;
import org.a2aproject.sdk.server.auth.TaskAuthorizationProvider;
import org.a2aproject.sdk.server.tasks.InMemoryTaskStore;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.jboss.logging.Logger;

/**
 * The A2A SDK's task store, backed by kagent's TaskStore service.
 *
 * <p>kagent, not the agent, owns the record of a conversation. The controller stores every task in
 * PostgreSQL, builds the conversation history the UI shows, and decides from task state when an
 * actor may be suspended. So an agent that skips this store can answer a message, but the controller
 * never learns that the task finished, and the actor is not suspended.
 *
 * <p>This class is the in-memory store of the SDK with write-through to the controller. The memory
 * copy serves the SDK's reads. Outside an actor (a laptop, a test) it is the whole store.
 *
 * <p>The protocol, per task:
 * <ol>
 *   <li>{@code CreateTask} for the first save, {@code UpdateTask} with {@code expected_version} for
 *       the next ones. The controller answers each with the new version. A save with a stale version
 *       fails, which protects against two writers.</li>
 *   <li>The first save carries the dispatch id (see {@link DispatchFence}).</li>
 *   <li>When a save puts the task in a final or waiting state, {@code SettleTask} tells the
 *       controller that the agent has stopped working on that version. The controller publishes the
 *       result to callers and then suspends the actor. Settle only after the work is really done.</li>
 * </ol>
 */
@Singleton
@Alternative
@Priority(50)
public class KagentTaskStore extends InMemoryTaskStore {

    private static final Logger LOG = Logger.getLogger(KagentTaskStore.class);
    private static final Duration RETRY_BUDGET = Duration.ofMinutes(2);

    private final KagentRuntime runtime;
    private final ControllerClient controller;
    private final DispatchFence dispatch;
    /** The controller's version of each task, which the next save must quote. */
    private final Map<String, Long> versions = new ConcurrentHashMap<>();
    /** Completes when a task's first save, with an active state, has reached the controller. */
    private final Map<String, CompletableFuture<Void>> activeSaved = new ConcurrentHashMap<>();

    @Inject
    KagentTaskStore(@Any Instance<TaskAuthorizationProvider> authorization, KagentRuntime runtime,
            ControllerClient controller, DispatchFence dispatch) {
        super(authorization);
        this.runtime = runtime;
        this.controller = controller;
        this.dispatch = dispatch;
    }

    @Override
    public synchronized void save(Task task, boolean isReplicated) {
        if (runtime.inActor() && !isReplicated) {
            persist(task);
        }
        super.save(task, isReplicated);
    }

    @Override
    public Task get(String taskId) {
        Task local = super.get(taskId);
        if (local != null || !runtime.inActor()) {
            return local;
        }
        // Not in memory, for example in a process that started after the task was saved.
        try {
            var stored = controller.call(RETRY_BUDGET, () -> controller.taskStore().getTask(
                    TaskStoreServiceGetTaskRequest.newBuilder().setSessionId(runtime.sessionId()).setTaskId(taskId).build()))
                    .getStored();
            versions.put(taskId, stored.getVersion());
            Task task = ProtoUtils.FromProto.task(org.a2aproject.sdk.grpc.Task.parseFrom(stored.getTask()));
            super.save(task, true);
            return task;
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
                return null;
            }
            throw e;
        } catch (com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IllegalStateException("the controller returned a task that is not an A2A task", e);
        }
    }

    /**
     * Blocks until the task's first active save has reached the controller. The agent calls this
     * before it does any real work, so the controller already knows the actor is busy when the model
     * call starts and cannot suspend it halfway.
     */
    public void awaitActive(String taskId, Duration timeout) throws InterruptedException, TimeoutException {
        if (!runtime.inActor()) {
            return;
        }
        try {
            activeSaved.computeIfAbsent(taskId, id -> new CompletableFuture<>()).get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("the first task save failed", e.getCause());
        }
    }

    private void persist(Task task) {
        String session = runtime.sessionId();
        var wire = ProtoUtils.ToProto.task(task).toByteString();
        Long known = versions.get(task.id());
        if (known == null) {
            known = existingVersion(session, task.id());
        }
        long version;
        if (known == 0) {
            var request = TaskStoreServiceCreateTaskRequest.newBuilder().setSessionId(session).setTask(wire);
            if (dispatch.current() != null) {
                request.setDispatchId(dispatch.current());
            }
            version = controller.call(RETRY_BUDGET, () -> controller.taskStore().createTask(request.build())).getVersion();
        } else {
            long expected = known;
            var request = TaskStoreServiceUpdateTaskRequest.newBuilder()
                    .setSessionId(session).setTask(wire).setExpectedVersion(expected);
            if (dispatch.current() != null) {
                request.setDispatchId(dispatch.current());
            }
            version = controller.call(RETRY_BUDGET, () -> controller.taskStore().updateTask(request.build())).getVersion();
        }
        versions.put(task.id(), version);
        LOG.debugf("saved task %s as %s, version %d", task.id(), task.status().state(), version);

        TaskState state = task.status().state();
        if (state.isFinal() || state.isInterrupted()) {
            settle(session, task.id(), version);
        } else {
            activeSaved.computeIfAbsent(task.id(), id -> new CompletableFuture<>()).complete(null);
        }
    }

    private long existingVersion(String session, String taskId) {
        try {
            return controller.call(RETRY_BUDGET, () -> controller.taskStore().getTask(
                    TaskStoreServiceGetTaskRequest.newBuilder().setSessionId(session).setTaskId(taskId).build()))
                    .getStored().getVersion();
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
                return 0;
            }
            throw e;
        }
    }

    private void settle(String session, String taskId, long version) {
        controller.call(RETRY_BUDGET, () -> controller.taskStore().settleTask(
                TaskStoreServiceSettleTaskRequest.newBuilder()
                        .setSessionId(session).setTaskId(taskId).setVersion(version).build()));
        LOG.debugf("settled task %s at version %d", taskId, version);
    }
}
