package com.alechilles.beacon.runtime.stats;

import com.alechilles.beacon.api.TelemetryEventContext;
import com.alechilles.beacon.api.TelemetryProjectHandle;
import com.alechilles.beacon.api.internal.TelemetryRuntimeApiImpl;
import com.alechilles.beacon.api.internal.TelemetryRuntimeOperations;
import com.alechilles.beacon.core.TelemetryCoreEngine;
import com.alechilles.beacon.crash.CrashReportClient;
import com.alechilles.beacon.crash.CrashReportEnvelope;
import com.alechilles.beacon.project.TelemetryProjectDescriptor;
import com.alechilles.beacon.project.TelemetryProjectRegistration;
import com.alechilles.beacon.reports.TelemetryReportOpenRequest;
import com.alechilles.beacon.runtime.TelemetryDataPaths;
import com.alechilles.beacon.runtime.TelemetryRuntimeSettings;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TelemetryRuntimeStatsHeartbeatServiceTest {

    @TempDir
    Path tempDir;

    @Test
    void playerCounterTracksUniqueReadyPlayersAndDisconnects() {
        TelemetryPlayerCounter counter = new TelemetryPlayerCounter();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        counter.markReady(first);
        counter.markReady(first);
        counter.markReady(second);
        counter.markDisconnected(first);

        assertEquals(1, counter.onlinePlayers());
    }

    @Test
    void projectHandleDoesNotQueueCustomChartSamples() {
        TelemetryRuntimeSettings settings = TelemetryRuntimeSettings.load(tempDir.resolve("Settings").resolve("runtime.json"), null);
        TelemetryDataPaths dataPaths = new TelemetryDataPaths(
                tempDir,
                settings.filePath(),
                tempDir.resolve("Settings").resolve("projects"),
                tempDir.resolve("Telemetry"),
                tempDir.resolve("Telemetry").resolve("crash-reports"),
                tempDir.resolve("Telemetry").resolve("events"),
                tempDir
        );
        TelemetryProjectDescriptor descriptor = TelemetryProjectDescriptor.fromJson(
                """
                {
                  "projectId": "example-mod",
                  "displayName": "Example Mod",
                  "ownerPluginIdentifiers": ["Example:Example Mod"],
                  "packagePrefixes": ["com.example.telemetry"],
                  "defaults": {
                    "destinationMode": "custom"
                  },
                  "customEndpoint": {
                    "url": "https://example.invalid/telemetry",
                    "eventUrl": "https://example.invalid/telemetry/event"
                  },
                  "stats": {
                    "enabled": true
                  }
                }
                """,
                null
        );
        TelemetryProjectRegistration registration = new TelemetryProjectRegistration(
                descriptor,
                "Example:Example Mod",
                "1.2.3",
                tempDir.resolve("Example Mod")
        );
        CapturingClient client = new CapturingClient(CrashReportClient.UploadResult.success(204));
        TelemetryCoreEngine engine = new TelemetryCoreEngine(
                settings,
                dataPaths,
                List.of(registration),
                List.of(new CrashReportEnvelope.LoadedModMetadata("Example:Example Mod", "1.2.3")),
                client,
                null,
                null
        );

        TelemetryProjectHandle handle = new TelemetryRuntimeApiImpl(new CoreRuntimeOperations(engine)).findProject("example-mod");
        handle.recordStatsWithContext(
                "chart_sample",
                com.alechilles.beacon.api.TelemetryEventContext.stats()
                        .featureKey("stats")
                        .entryPoint("custom_chart")
                        .runtimeSide("server")
                        .detail("chartId", "language")
                        .detail("value", "English")
                        .build()
        );

        assertEquals(0, engine.flushPendingReportsNow("test-chart-sample").attempted());
        assertEquals(0, client.payloads.size());
    }

    private static final class CoreRuntimeOperations implements TelemetryRuntimeOperations {
        private final TelemetryCoreEngine engine;

        private CoreRuntimeOperations(TelemetryCoreEngine engine) {
            this.engine = engine;
        }

        @Override
        public boolean isEnabled() {
            return engine.isEnabled();
        }

        @Nonnull
        @Override
        public List<TelemetryProjectRegistration> projects() {
            return engine.projects();
        }

        @Nullable
        @Override
        public TelemetryProjectRegistration findProject(@Nonnull String projectId) {
            return engine.findProject(projectId);
        }

        @Override
        public boolean isProjectEnabled(@Nonnull String projectId) {
            return engine.isProjectEnabled(projectId);
        }

        @Override
        public boolean requestFlush(@Nullable String projectId) {
            return engine.triggerFlushAsync(projectId);
        }

        @Override
        public boolean captureTestReport(@Nonnull String projectId, @Nullable String detail) {
            return false;
        }

        @Override
        public boolean openReportPage(@Nonnull String projectId,
                                      @Nonnull Ref<EntityStore> playerEntityRef,
                                      @Nonnull Store<EntityStore> store,
                                      @Nonnull PlayerRef playerRef,
                                      @Nonnull TelemetryReportOpenRequest request) {
            return false;
        }

        @Override
        public void recordBreadcrumb(@Nonnull String projectId, @Nonnull String category, @Nonnull String detail) {
            engine.recordBreadcrumb(projectId, category, detail);
        }

        @Override
        public void captureSetupFailure(@Nonnull String projectId, @Nullable Throwable throwable) {
            engine.captureSetupFailure(projectId, throwable);
        }

        @Override
        public void captureStartFailure(@Nonnull String projectId, @Nullable Throwable throwable) {
            engine.captureStartFailure(projectId, throwable);
        }

        @Override
        public void recordErrorWithContext(@Nonnull String projectId,
                                           @Nonnull String eventName,
                                           @Nullable Throwable throwable,
                                           @Nullable TelemetryEventContext context) {
            engine.recordErrorWithContext(projectId, eventName, throwable, context);
        }

        @Override
        public void recordLifecycleWithContext(@Nonnull String projectId,
                                               @Nonnull String eventName,
                                               int durationMs,
                                               boolean success,
                                               @Nullable TelemetryEventContext context) {
            engine.recordLifecycleWithContext(projectId, eventName, durationMs, success, context);
        }

        @Override
        public void recordPerformanceWithContext(@Nonnull String projectId,
                                                 @Nonnull String eventName,
                                                 int durationMs,
                                                 @Nullable Double metricValue,
                                                 @Nullable TelemetryEventContext context) {
            engine.recordPerformanceWithContext(projectId, eventName, durationMs, metricValue, context);
        }

        @Override
        public void recordUsageWithContext(@Nonnull String projectId,
                                           @Nonnull String eventName,
                                           @Nullable TelemetryEventContext context) {
            engine.recordUsageWithContext(projectId, eventName, context);
        }

        @Override
        public void recordStatsWithContext(@Nonnull String projectId,
                                           @Nonnull String eventName,
                                           @Nullable TelemetryEventContext context) {
            engine.recordStatsWithContext(projectId, eventName, context);
        }

        @Override
        public void recordAggregateStatsHeartbeat(@Nonnull List<TelemetryProjectRegistration> projects,
                                                  @Nonnull TelemetryPlayerIntervalSnapshot players) {
            engine.recordAggregateStatsHeartbeat(projects, players);
        }

        @Override
        public void recordAggregateStatsHeartbeat(@Nonnull List<TelemetryProjectRegistration> projects,
                                                  int playersOnline) {
            engine.recordAggregateStatsHeartbeat(projects, playersOnline);
        }
    }

    private static final class CapturingClient implements CrashReportClient {
        private final Queue<UploadResult> responses = new ArrayDeque<>();
        private final java.util.ArrayList<String> payloads = new java.util.ArrayList<>();

        private CapturingClient(UploadResult... uploadResults) {
            for (UploadResult uploadResult : uploadResults) {
                responses.add(uploadResult);
            }
        }

        @Override
        public UploadResult upload(DeliveryTarget target, String payloadJson) {
            payloads.add(payloadJson);
            UploadResult next = responses.poll();
            return next == null ? UploadResult.success(200) : next;
        }
    }
}
