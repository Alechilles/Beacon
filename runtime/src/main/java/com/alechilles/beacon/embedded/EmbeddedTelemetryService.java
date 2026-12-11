package com.alechilles.beacon.embedded;

import com.alechilles.beacon.api.TelemetryBreadcrumbContext;
import com.alechilles.beacon.api.TelemetryDiagnosticBundle;
import com.alechilles.beacon.api.TelemetryDiagnosticBundleResult;
import com.alechilles.beacon.api.TelemetryEventContext;
import com.alechilles.beacon.api.TelemetryProjectHandle;
import com.alechilles.beacon.consent.TelemetryConsentSnapshot;
import com.alechilles.beacon.consent.TelemetryConsentCapabilities;
import com.alechilles.beacon.consent.TelemetryConsentCoordinator;
import com.alechilles.beacon.consent.TelemetryConsentStateStore;
import com.alechilles.beacon.coordinator.TelemetryCoordinatorBridge;
import com.alechilles.beacon.coordinator.TelemetryCoordinatorRegistry;
import com.alechilles.beacon.diagnostic.TelemetryDiagnosticBundleBridge;
import com.alechilles.beacon.coordinator.TelemetryProjectContributionBridge;
import com.alechilles.beacon.coordinator.TelemetryProjectContributionRegistry;
import com.alechilles.beacon.coordinator.TelemetryServerVerificationResult;
import com.alechilles.beacon.core.TelemetryCoreEngine;
import com.alechilles.beacon.crash.CrashReportClient;
import com.alechilles.beacon.crash.CrashReportEnvelope;
import com.alechilles.beacon.project.TelemetryProjectDescriptor;
import com.alechilles.beacon.project.TelemetryProjectRegistration;
import com.alechilles.beacon.project.TelemetryProjectOverride;
import com.alechilles.beacon.report.ManualReportEnvelope;
import com.alechilles.beacon.report.ManualReportSubmission;
import com.alechilles.beacon.report.PlayerReportRuntimeContext;
import com.alechilles.beacon.reports.TelemetryReportCoordinator;
import com.alechilles.beacon.reports.TelemetryReportOpenRequest;
import com.alechilles.beacon.runtime.TelemetryConsentRuntime;
import com.alechilles.beacon.runtime.TelemetryConsentBridgePayload;
import com.alechilles.beacon.runtime.TelemetryBreadcrumbBridgePayload;
import com.alechilles.beacon.runtime.TelemetryDataPaths;
import com.alechilles.beacon.runtime.TelemetryManualReportBridgePayload;
import com.alechilles.beacon.runtime.TelemetryProjectOverrideStore;
import com.alechilles.beacon.runtime.TelemetryRuntimeDiagnostics;
import com.alechilles.beacon.runtime.TelemetryRuntimeSettings;
import com.alechilles.beacon.runtime.host.TelemetryCommandRuntime;
import com.alechilles.beacon.runtime.host.TelemetryRuntimeHostHandle;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.events.RemoveWorldEvent;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

/**
 * Embedded telemetry runtime for one owning consumer mod.
 */
public final class EmbeddedTelemetryService implements EmbeddedTelemetryHandle, TelemetryConsentRuntime {

    private final TelemetryProjectRegistration project;
    private final TelemetryDataPaths dataPaths;
    private final TelemetryProjectOverrideStore overrideStore;
    private final TelemetryRuntimeSettings settings;
    private final TelemetryRuntimeHostHandle hostHandle;
    private final HytaleLogger logger;
    private final String disabledReason;
    private final TelemetryConsentStateStore consentStateStore;
    private List<TelemetryProjectRegistration> consentProjects;
    private boolean contributed;
    private String contributionToken;
    private ContributionBridge contributionBridge;
    private final ArrayDeque<BufferedOperation> bufferedOperations = new ArrayDeque<>();
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean shutdown = new AtomicBoolean(false);

    private static final int MAX_BUFFERED_CONTRIBUTION_OPERATIONS = 64;

    private EmbeddedTelemetryService(@Nonnull String projectId,
                                     @Nonnull String displayName,
                                     @Nullable HytaleLogger logger,
                                     @Nonnull String disabledReason) {
        this.project = nullRegistration(projectId, displayName);
        this.dataPaths = null;
        this.overrideStore = null;
        this.settings = null;
        this.hostHandle = null;
        this.logger = logger;
        this.disabledReason = disabledReason;
        this.consentStateStore = null;
        this.consentProjects = List.of(this.project);
        if (logger != null) {
            logger.at(Level.INFO).log("Embedded telemetry is disabled: " + disabledReason);
        }
    }

    private EmbeddedTelemetryService(@Nonnull TelemetryRuntimeSettings settings,
                                     @Nonnull TelemetryDataPaths dataPaths,
                                     @Nonnull TelemetryProjectRegistration project,
                                     @Nonnull TelemetryRuntimeHostHandle hostHandle,
                                     @Nullable HytaleLogger logger) {
        this.project = project;
        this.dataPaths = dataPaths;
        this.overrideStore = new TelemetryProjectOverrideStore(logger);
        this.consentStateStore = new TelemetryConsentStateStore(logger);
        this.settings = settings;
        this.hostHandle = hostHandle;
        this.logger = logger;
        this.disabledReason = null;
        this.consentProjects = List.of(project);
    }

    @Nonnull
    public static EmbeddedTelemetryService disabled(@Nonnull String projectId,
                                                    @Nonnull String displayName,
                                                    @Nullable HytaleLogger logger,
                                                    @Nonnull String disabledReason) {
        return new EmbeddedTelemetryService(projectId, displayName, logger, disabledReason);
    }

    @Nonnull
    static EmbeddedTelemetryService fromHost(@Nonnull TelemetryRuntimeSettings settings,
                                             @Nonnull TelemetryDataPaths dataPaths,
                                             @Nonnull TelemetryProjectRegistration project,
                                             @Nonnull TelemetryRuntimeHostHandle hostHandle,
                                             @Nullable HytaleLogger logger) {
        return new EmbeddedTelemetryService(settings, dataPaths, project, hostHandle, logger);
    }

    @Nonnull
    static EmbeddedTelemetryService fromContribution(@Nonnull TelemetryRuntimeSettings settings,
                                                     @Nonnull TelemetryDataPaths dataPaths,
                                                     @Nonnull TelemetryProjectRegistration project,
                                                     @Nonnull TelemetryRuntimeHostHandle hostHandle,
                                                     @Nonnull String hostPluginIdentifier,
                                                     @Nonnull String hostPluginVersion,
                                                     @Nonnull String descriptorHash,
                                                     @Nullable HytaleLogger logger) {
        EmbeddedTelemetryService service = new EmbeddedTelemetryService(
                settings,
                dataPaths,
                project,
                hostHandle,
                logger
        );
        service.configureContribution(hostPluginIdentifier, hostPluginVersion, descriptorHash);
        return service;
    }

    private void configureContribution(@Nonnull String hostPluginIdentifier,
                                       @Nonnull String hostPluginVersion,
                                       @Nonnull String descriptorHash) {
        contributed = true;
        contributionBridge = new ContributionBridge(
                hostPluginIdentifier,
                hostPluginVersion,
                descriptorHash
        );
        contributionToken = TelemetryProjectContributionRegistry.register(contributionBridge);
        reconcileActiveCoordinator();
    }

    @Nullable
    private TelemetryProjectHandle hostProjectHandle() {
        return hostProjectHandle(project.projectId());
    }

    @Nullable
    private TelemetryProjectHandle hostProjectHandle(@Nonnull String projectId) {
        return hostHandle == null ? null : hostHandle.api().findProject(projectId);
    }

    @Nonnull
    @Override
    public String projectId() {
        return project.projectId();
    }

    @Nonnull
    @Override
    public String displayName() {
        return project.displayName();
    }

    @Override
    public boolean isEnabled() {
        if (contributed && !started.get()) {
            return project.isEnabled();
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            Map<String, Object> activeDiagnostics = active.consentProjectDiagnostics(project.projectId());
            if (!activeDiagnostics.isEmpty()) {
                return TelemetryConsentBridgePayload.projectDiagnosticsFromSummary(activeDiagnostics).enabled();
            }
            return active.isProjectEnabled(project.projectId());
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            return hostProject.isEnabled();
        }
        return false;
    }

    @Nullable
    @Override
    public String disabledReason() {
        return disabledReason;
    }

    boolean isDisabled() {
        return disabledReason != null;
    }

    @Nullable
    TelemetryProjectRegistration project() {
        return project;
    }

    @Nullable
    public String activeCoordinatorProviderId() {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        return active == null ? null : active.providerId();
    }

    public boolean ownsActiveCoordinator() {
        if (hostHandle != null) {
            return hostHandle.ownsActiveCoordinator();
        }
        // Kept for its side effect: activeBridge() can activate and reconcile the winning coordinator.
        TelemetryCoordinatorRegistry.activeBridge();
        return false;
    }

    @Nonnull
    TelemetryCommandRuntime commandRuntime() {
        return new EmbeddedCommandRuntime();
    }

    public int registeredProjectCount() {
        return projects().size();
    }

    @Nonnull
    public List<TelemetryProjectRegistration> projects() {
        return commandProjects();
    }

    @Nonnull
    public List<TelemetryProjectRegistration> commandProjects() {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return projectsFromSummaries(activeProjects(active));
        }
        return currentConsentProjects();
    }

    @Nullable
    public TelemetryProjectRegistration findProject(@Nonnull String projectId) {
        return commandProject(projectId);
    }

    @Nullable
    public TelemetryProjectRegistration commandProject(@Nonnull String projectId) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            TelemetryProjectRegistration project = projectFromSummary(active.findProjectSummary(projectId));
            if (project != null) {
                return project;
            }
            return projectFromSummary(active.consentProjectDiagnostics(projectId));
        }
        return findConsentProject(projectId);
    }

    public boolean commandProjectEnabled(@Nonnull String projectId) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            Map<String, Object> activeDiagnostics = active.consentProjectDiagnostics(projectId);
            if (!activeDiagnostics.isEmpty()) {
                return TelemetryConsentBridgePayload.projectDiagnosticsFromSummary(activeDiagnostics).enabled();
            }
            return active.isProjectEnabled(projectId);
        }
        TelemetryProjectHandle hostProject = hostProjectHandle(projectId);
        if (hostProject != null) {
            return hostProject.isEnabled();
        }
        return project != null
                && project.projectId().equalsIgnoreCase(projectId.trim())
                && isEnabled();
    }

    public int pendingReports(@Nullable String projectId) {
        return commandPendingReports(projectId);
    }

    public int commandPendingReports(@Nullable String projectId) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            if (projectId == null) {
                Map<String, Object> activeDiagnostics = active.consentDiagnostics();
                return activeDiagnostics.isEmpty()
                        ? 0
                        : TelemetryConsentBridgePayload.diagnosticsFromSummary(activeDiagnostics).totalPendingReports();
            }
            Map<String, Object> activeDiagnostics = active.consentProjectDiagnostics(projectId);
            return activeDiagnostics.isEmpty()
                    ? 0
                    : TelemetryConsentBridgePayload.projectDiagnosticsFromSummary(activeDiagnostics).pendingReports();
        }
        return 0;
    }

    @Nonnull
    public String lastFlushResult() {
        return commandLastFlushResult();
    }

    @Nonnull
    public String commandLastFlushResult() {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            Map<String, Object> activeDiagnostics = active.consentDiagnostics();
            if (activeDiagnostics.isEmpty()) {
                return "<unavailable>";
            }
            return TelemetryConsentBridgePayload.diagnosticsFromSummary(activeDiagnostics).lastFlushResult();
        }
        return disabledReason == null ? "<unavailable>" : disabledReason;
    }

    public boolean requestFlush(@Nullable String projectId) {
        return commandFlush(projectId);
    }

    @Nonnull
    public TelemetryServerVerificationResult requestServerVerification() {
        return requestServerVerification(null);
    }

    @Nonnull
    public TelemetryServerVerificationResult requestServerVerification(@Nullable String claimToken) {
        return commandServerVerification(claimToken);
    }

    @Nonnull
    public TelemetryServerVerificationResult commandServerVerification() {
        return commandServerVerification(null);
    }

    @Nonnull
    public TelemetryServerVerificationResult commandServerVerification(@Nullable String claimToken) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            TelemetryServerVerificationResult activeResult = active.requestServerVerification(claimToken);
            if (activeResult.status() != TelemetryServerVerificationResult.Status.UNAVAILABLE) {
                return activeResult;
            }
        }
        return TelemetryServerVerificationResult.unavailable(disabledReason == null ? "runtime_unavailable" : disabledReason);
    }

    public boolean commandFlush(@Nullable String projectId) {
        if (contributed) {
            if (projectId != null && !project.projectId().equalsIgnoreCase(projectId.trim())) {
                return false;
            }
            return Boolean.TRUE.equals(dispatchContribution("flush", Map.of("reason", "command"), null).get("accepted"));
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            return active.requestFlush(projectId);
        }
        if (hostHandle != null) {
            if (projectId == null) {
                return hostHandle.api().requestFlush();
            }
            TelemetryProjectHandle hostProject = hostProjectHandle(projectId);
            return hostProject != null && hostProject.requestFlush();
        }
        return projectId == null ? requestFlush() : project != null
                && project.projectId().equalsIgnoreCase(projectId.trim())
                && requestFlush();
    }

    public boolean captureTestReport(@Nonnull String projectId, @Nullable String detail) {
        return commandCaptureTestReport(projectId, detail);
    }

    public boolean commandCaptureTestReport(@Nonnull String projectId, @Nullable String detail) {
        if (contributed) {
            return project.projectId().equalsIgnoreCase(projectId.trim())
                    && dispatchContribution("test_report", detail == null ? Map.of() : Map.of("detail", detail), null)
                    .getOrDefault("accepted", false) == Boolean.TRUE;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            return active.captureTestReport(projectId, detail);
        }
        if (hostHandle != null) {
            return hostHandle.captureTestReport(projectId, detail);
        }
        return project != null
                && project.projectId().equalsIgnoreCase(projectId.trim())
                && captureTestReport(detail);
    }

@Nullable
    public TelemetryRuntimeDiagnostics.ProjectDiagnostics projectDiagnostics(@Nonnull String projectId) {
        return consentProjectDiagnostics(projectId);
    }

    public boolean openConsentPage(@Nonnull Ref<EntityStore> playerEntityRef,
                                   @Nonnull Store<EntityStore> store,
                                   @Nonnull PlayerRef playerRef,
                                   boolean firstRun) {
        return new TelemetryConsentCoordinator(this, logger).openConsentPage(playerEntityRef, store, playerRef, firstRun);
    }

    public boolean openReportPage(@Nonnull String projectId,
                                  @Nonnull Ref<EntityStore> playerEntityRef,
                                  @Nonnull Store<EntityStore> store,
                                  @Nonnull PlayerRef playerRef,
                                  @Nonnull TelemetryReportOpenRequest request) {
        return new TelemetryReportCoordinator(commandRuntime(), logger).openReportPage(projectId, playerEntityRef, store, playerRef, request);
    }

    @Nonnull
    public List<TelemetryProjectRegistration> manualReportProjects() {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return manualReportProjectsFromSummaries(active.manualReportProjectSummaries());
        }
        return project != null && project.descriptor().reports().enabled() ? List.of(project) : List.of();
    }

    @Nullable
    public TelemetryProjectRegistration findManualReportProject(@Nonnull String projectId) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return projectFromSummary(active.findManualReportProjectSummary(projectId));
        }
        return project != null
                && project.projectId().equalsIgnoreCase(projectId.trim())
                && project.descriptor().reports().enabled()
                ? project
                : null;
    }

    @Nonnull
    public TelemetryRuntimeSettings.ManualReportSettings manualReportSettings() {
        return settings.manualReports();
    }

    @Nonnull
    public PlayerReportRuntimeContext currentPlayerReportRuntimeContext() {
        return PlayerReportRuntimeContext.UNKNOWN;
    }

    @Nonnull
    @Override
    public TelemetryDiagnosticBundleResult submitDiagnosticBundle(
            @Nonnull TelemetryDiagnosticBundle bundle
    ) {
        return submitDiagnosticBundle(project.projectId(), bundle);
    }

    @Nonnull
    public TelemetryDiagnosticBundleResult submitDiagnosticBundle(
            @Nonnull String projectId,
            @Nonnull TelemetryDiagnosticBundle bundle
    ) {
        if (contributed) {
            if (!project.projectId().equalsIgnoreCase(projectId.trim())) {
                return new TelemetryDiagnosticBundleResult(
                        TelemetryDiagnosticBundleResult.Status.REJECTED,
                        "contribution_project_mismatch"
                );
            }
            TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
            if (active != null && !active.isDiagnosticsEnabled(projectId)) {
                return new TelemetryDiagnosticBundleResult(
                        TelemetryDiagnosticBundleResult.Status.DISABLED,
                        "diagnostic_telemetry_disabled"
                );
            }
            return TelemetryDiagnosticBundleBridge.resultFromMap(dispatchContribution(
                    "diagnostic_bundle",
                    Map.of("bundle", TelemetryDiagnosticBundleBridge.bundleToMap(bundle)),
                    null
            ));
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            if (!active.isDiagnosticsEnabled(projectId)) {
                return new TelemetryDiagnosticBundleResult(
                        TelemetryDiagnosticBundleResult.Status.DISABLED,
                        "diagnostic_telemetry_disabled"
                );
            }
            return TelemetryDiagnosticBundleBridge.resultFromMap(active.submitDiagnosticBundle(
                    projectId,
                    TelemetryDiagnosticBundleBridge.bundleToMap(bundle)
            ));
        }
        return new TelemetryDiagnosticBundleResult(
                TelemetryDiagnosticBundleResult.Status.DISABLED,
                "embedded_telemetry_disabled"
        );
    }

    @Nonnull
    public ManualReportEnvelope.CreateResult submitManualReport(@Nonnull String projectId,
                                                                @Nonnull ManualReportSubmission submission,
                                                                @Nullable PlayerReportRuntimeContext playerContext) {
        if (contributed) {
            if (!project.projectId().equalsIgnoreCase(projectId.trim())) {
                return new ManualReportEnvelope.CreateResult(null, List.of("contribution_project_mismatch"));
            }
            return manualReportResultFromMap(dispatchContribution(
                    "manual_report",
                    Map.of(
                            "submission", submissionToMap(submission),
                            "playerContext", playerContextToMap(playerContext)
                    ),
                    null
            ));
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return manualReportResultFromMap(active.submitManualReport(
                    projectId,
                    submissionToMap(submission),
                    playerContextToMap(playerContext)
            ));
        }
        return new ManualReportEnvelope.CreateResult(null, List.of("embedded_telemetry_disabled"));
    }

    @Nonnull
    public String manualReportReceiptStatus(@Nonnull String reportId) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return active.manualReportReceiptStatus(reportId);
        }
        return "unknown";
    }

    @Nonnull
    public List<ManualReportEnvelope> manualReportsForReview(int maxReportsPerProject) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return TelemetryManualReportBridgePayload.envelopesFromSummaries(active.manualReportsForReview(maxReportsPerProject));
        }
        return List.of();
    }

    public boolean approveManualReport(@Nonnull String reportId) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return active.approveManualReport(reportId);
        }
        return false;
    }

    public boolean rejectManualReport(@Nonnull String reportId) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return active.rejectManualReport(reportId);
        }
        return false;
    }

    @Nonnull
    public List<String> submittedManualReportAuditLines(int maxLines) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return active.submittedManualReportAuditLines(maxLines);
        }
        return List.of();
    }
    @Nonnull
    @Override
    public List<TelemetryProjectRegistration> unreviewedConsentProjects() {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return List.of();
        }
        TelemetryDataPaths consentPaths = consentDataPaths();
        if (consentStateStore == null || consentPaths == null) {
            return List.of();
        }
        return consentStateStore.unreviewedProjects(consentPaths.consentStateFile(), currentConsentProjects());
    }

    @Nonnull
    @Override
    public List<String> addedConsentCategories(@Nonnull String projectId) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return List.of();
        }
        TelemetryDataPaths consentPaths = consentDataPaths();
        TelemetryProjectRegistration consentProject = findConsentProject(projectId);
        return consentStateStore == null || consentPaths == null || consentProject == null
                ? List.of()
                : consentStateStore.addedSupportedCategories(consentPaths.consentStateFile(), consentProject);
    }

    @Override
    public boolean isConsentNoticeShown(@Nonnull String viewerKey,
                                        @Nonnull List<TelemetryProjectRegistration> projects) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return false;
        }
        TelemetryDataPaths consentPaths = consentDataPaths();
        return consentStateStore != null
                && consentPaths != null
                && consentStateStore.isNoticeShown(consentPaths.consentStateFile(), viewerKey, projects);
    }

    @Override
    public boolean markConsentNoticeShown(@Nonnull String viewerKey,
                                          @Nonnull List<TelemetryProjectRegistration> projects) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return false;
        }
        TelemetryDataPaths consentPaths = consentDataPaths();
        return consentStateStore != null
                && consentPaths != null
                && consentStateStore.markNoticeShown(consentPaths.consentStateFile(), viewerKey, projects);
    }

    @Override
    public void recordConsentPromptShown(@Nonnull String viewerKey,
                                         @Nonnull List<TelemetryProjectRegistration> projects) {
        if (hostHandle != null) {
            hostHandle.recordConsentPromptShown(viewerKey, projects);
        }
    }

    @Override
    public void recordConsentUiOpened(@Nonnull String viewerKey,
                                      @Nonnull List<TelemetryProjectRegistration> projects) {
        if (hostHandle != null) {
            hostHandle.recordConsentUiOpened(viewerKey, projects);
        }
    }

    @Override
    public boolean applyConsentToAll(@Nonnull TelemetryConsentSnapshot snapshot) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return active.applyConsentToAll(TelemetryConsentBridgePayload.snapshotSummary(snapshot));
        }
        return applyLocalConsentToAll(snapshot);
    }

    private boolean applyLocalConsentToAll(@Nonnull TelemetryConsentSnapshot snapshot) {
        boolean appliedAll = true;
        for (TelemetryProjectRegistration project : currentConsentProjects()) {
            appliedAll &= applyLocalConsent(project.projectId(), clampToSupported(snapshot, supportedSnapshot(project)));
        }
        return appliedAll;
    }

    @Override
    public boolean applyConsentCategoryToAll(@Nonnull String category, boolean enabled) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return active.applyConsentCategoryToAll(category, enabled);
        }
        return applyLocalConsentCategoryToAll(category, enabled);
    }

    private boolean applyLocalConsentCategoryToAll(@Nonnull String category, boolean enabled) {
        boolean appliedAll = true;
        for (TelemetryProjectRegistration project : currentConsentProjects()) {
            TelemetryConsentSnapshot supported = supportedSnapshot(project);
            if (!supported.categoryEnabled(category)) {
                continue;
            }
            TelemetryRuntimeDiagnostics.ProjectDiagnostics diagnostics = buildProjectDiagnostics(project);
            TelemetryConsentSnapshot current = diagnostics.consentSnapshot();
            appliedAll &= applyLocalConsent(project.projectId(), current.withCategory(category, enabled));
        }
        return appliedAll;
    }

    @Override
    public boolean applyConsent(@Nonnull String projectId, @Nonnull TelemetryConsentSnapshot snapshot) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return active.applyConsent(projectId, TelemetryConsentBridgePayload.snapshotSummary(snapshot));
        }
        return applyLocalConsent(projectId, snapshot);
    }

    private boolean applyLocalConsent(@Nonnull String projectId, @Nonnull TelemetryConsentSnapshot snapshot) {
        TelemetryProjectRegistration project = findConsentProject(projectId);
        TelemetryDataPaths consentPaths = consentDataPaths();
        if (project == null || consentPaths == null || overrideStore == null) {
            return false;
        }
        TelemetryConsentSnapshot supported = supportedSnapshot(project);
        TelemetryConsentSnapshot normalized = clampToSupported(snapshot, supported);
        Path overrideFile = consentPaths.projectOverrideFile(project.projectId());
        boolean saved = saveConsent(overrideFile, normalized, supported);
        Path embeddedOverrideFile = embeddedProjectOverrideFile(consentPaths, project);
        if (embeddedOverrideFile != null && !embeddedOverrideFile.equals(overrideFile)) {
            saved = saved && saveConsent(embeddedOverrideFile, normalized, supported);
        }
        if (!saved) {
            return false;
        }
        TelemetryProjectOverride override = overrideStore.load(overrideFile);
        if (override != null) {
            replaceConsentProject(project.withOverride(override));
        }
        return applyRuntimeConsent(project.projectId(), normalized);
    }

    private boolean saveConsent(@Nonnull Path overrideFile,
                                @Nonnull TelemetryConsentSnapshot snapshot,
                                @Nonnull TelemetryConsentSnapshot supported) {
        return overrideStore.saveConsentSnapshot(overrideFile, snapshot, supported);
    }

    private boolean applyRuntimeConsent(@Nonnull String projectId, @Nonnull TelemetryConsentSnapshot snapshot) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return active.applyConsent(projectId, TelemetryConsentBridgePayload.snapshotSummary(snapshot));
        }
        if (hostHandle != null) {
            TelemetryProjectHandle runtimeProject = hostProjectHandle(projectId);
            boolean applied = hostHandle.applyConsent(projectId, snapshot);
            if (runtimeProject == null && !applied) {
                return findConsentProject(projectId) != null;
            }
            return runtimeProject == null || applied;
        }
        return false;
    }

    @Override
    public boolean markConsentReviewed(@Nonnull String projectId) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            return active.markConsentReviewed(projectId);
        }
        if (hostHandle != null && hostHandle.markConsentReviewed(projectId)) {
            return true;
        }
        TelemetryProjectRegistration project = findConsentProject(projectId);
        TelemetryDataPaths consentPaths = consentDataPaths();
        return project != null
                && consentStateStore != null
                && consentPaths != null
                && consentStateStore.markReviewed(consentPaths.consentStateFile(), project);
    }

    @Override
    public boolean setProjectEnabled(boolean enabled) {
        if (dataPaths == null || overrideStore == null) {
            return false;
        }
        boolean saved = overrideStore.saveProjectEnabled(dataPaths.projectOverrideFile(project.projectId()), enabled);
        return saved && applyProjectEnabled(enabled);
    }

    @Override
    public boolean setBreadcrumbsEnabled(boolean enabled) {
        if (dataPaths == null || overrideStore == null) {
            return false;
        }
        boolean saved = overrideStore.saveBreadcrumbsEnabled(dataPaths.projectOverrideFile(project.projectId()), enabled);
        return saved && applyBreadcrumbsEnabled(enabled);
    }

    private boolean applyProjectEnabled(boolean enabled) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            return active.setProjectEnabled(project.projectId(), enabled);
        }
        if (hostHandle != null) {
            return hostHandle.setProjectEnabled(project.projectId(), enabled);
        }
        return false;
    }

    private boolean applyBreadcrumbsEnabled(boolean enabled) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            return active.setBreadcrumbsEnabled(project.projectId(), enabled);
        }
        if (hostHandle != null) {
            return hostHandle.setBreadcrumbsEnabled(project.projectId(), enabled);
        }
        return false;
    }

    @Override
    public void start() {
        if (shutdown.get()) {
            return;
        }
        if (contributed) {
            if (!started.compareAndSet(false, true)) {
                return;
            }
            if (hostHandle != null) {
                hostHandle.start();
            }
            drainContributionBuffer();
            return;
        }
        if (hostHandle != null) {
            hostHandle.start();
        }
    }

    @Override
    public void shutdown() {
        if (!shutdown.compareAndSet(false, true)) {
            return;
        }
        if (contributed) {
            String token = contributionToken;
            contributionToken = null;
            bufferedOperations.clear();
            if (token != null) {
                TelemetryProjectContributionRegistry.unregister(token);
                reconcileActiveCoordinator();
            }
            if (hostHandle != null) {
                hostHandle.shutdown();
            }
            return;
        }
        if (hostHandle != null) {
            hostHandle.shutdown();
        }
    }

    @Override
    public void recordBreadcrumb(@Nonnull String category, @Nonnull String detail) {
        recordBreadcrumb(TelemetryBreadcrumbContext.of(category, detail));
    }

    @Override
    public void recordBreadcrumb(@Nonnull TelemetryBreadcrumbContext context) {
        TelemetryBreadcrumbContext normalized = context.normalize();
        if (contributed) {
            dispatchContribution(
                    "breadcrumb",
                    Map.of(
                            "category", normalized.category(),
                            "detail", normalized.detail(),
                            "context", TelemetryBreadcrumbBridgePayload.summary(normalized)
                    ),
                    null
            );
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordBreadcrumb(
                    project.projectId(),
                    normalized.category(),
                    normalized.detail(),
                    TelemetryBreadcrumbBridgePayload.summary(normalized)
            );
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordBreadcrumb(normalized);
        }
    }

    public void clearBreadcrumbs() {
    }

    @Override
    public void captureSetupFailure(@Nullable Throwable throwable) {
        if (contributed) {
            dispatchContribution("capture_setup", Map.of(), throwable);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.captureSetupFailure(project.projectId(), throwable);
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.captureSetupFailure(throwable);
        }
    }

    @Override
    public void captureStartFailure(@Nullable Throwable throwable) {
        if (contributed) {
            dispatchContribution("capture_start", Map.of(), throwable);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.captureStartFailure(project.projectId(), throwable);
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.captureStartFailure(throwable);
        }
    }

    @Override
    public void recordError(@Nonnull String eventName, @Nullable Throwable throwable, @Nullable String detail) {
        if (contributed) {
            dispatchContribution("error", Map.of(
                    "eventName", eventName,
                    "details", detailsFrom(detail)
            ), throwable);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordError(project.projectId(), eventName, throwable, detailsFrom(detail));
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordError(eventName, throwable, detail);
        }
    }

    @Override
    public void recordErrorWithContext(@Nonnull String eventName, @Nullable Throwable throwable, @Nullable TelemetryEventContext context) {
        if (contributed) {
            dispatchContribution("error", Map.of(
                    "eventName", eventName,
                    "details", detailsFrom(context)
            ), throwable);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordError(project.projectId(), eventName, throwable, detailsFrom(context));
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordErrorWithContext(eventName, throwable, context);
        }
    }

    @Override
    public void recordLifecycle(@Nonnull String eventName, int durationMs, boolean success, @Nullable String detail) {
        if (contributed) {
            dispatchContribution("lifecycle", Map.of(
                    "eventName", eventName,
                    "durationMs", durationMs,
                    "success", success,
                    "details", detailsFrom(detail)
            ), null);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordLifecycle(project.projectId(), eventName, durationMs, success, detailsFrom(detail));
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordLifecycle(eventName, durationMs, success, detail);
        }
    }

    @Override
    public void recordLifecycleWithContext(@Nonnull String eventName, int durationMs, boolean success, @Nullable TelemetryEventContext context) {
        if (contributed) {
            dispatchContribution("lifecycle", Map.of(
                    "eventName", eventName,
                    "durationMs", durationMs,
                    "success", success,
                    "details", detailsFrom(context)
            ), null);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordLifecycle(project.projectId(), eventName, durationMs, success, detailsFrom(context));
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordLifecycleWithContext(eventName, durationMs, success, context);
        }
    }

    @Override
    public void recordPerformance(@Nonnull String eventName, int durationMs, @Nullable Double metricValue, @Nullable String detail) {
        if (contributed) {
            LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
            payload.put("eventName", eventName);
            payload.put("durationMs", durationMs);
            if (metricValue != null) {
                payload.put("metricValue", metricValue);
            }
            payload.put("details", detailsFrom(detail));
            dispatchContribution("performance", payload, null);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordPerformance(project.projectId(), eventName, durationMs, metricValue, detailsFrom(detail));
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordPerformance(eventName, durationMs, metricValue, detail);
        }
    }

    @Override
    public void recordPerformanceWithContext(@Nonnull String eventName, int durationMs, @Nullable Double metricValue, @Nullable TelemetryEventContext context) {
        if (contributed) {
            LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
            payload.put("eventName", eventName);
            payload.put("durationMs", durationMs);
            if (metricValue != null) {
                payload.put("metricValue", metricValue);
            }
            payload.put("details", detailsFrom(context));
            dispatchContribution("performance", payload, null);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordPerformance(project.projectId(), eventName, durationMs, metricValue, detailsFrom(context));
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordPerformanceWithContext(eventName, durationMs, metricValue, context);
        }
    }

    @Override
    public void recordUsage(@Nonnull String eventName, @Nullable String detail) {
        if (contributed) {
            dispatchContribution("usage", Map.of(
                    "eventName", eventName,
                    "details", detailsFrom(detail)
            ), null);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordUsage(project.projectId(), eventName, detailsFrom(detail));
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordUsage(eventName, detail);
        }
    }

    @Override
    public void recordUsageWithContext(@Nonnull String eventName, @Nullable TelemetryEventContext context) {
        if (contributed) {
            dispatchContribution("usage", Map.of(
                    "eventName", eventName,
                    "details", detailsFrom(context)
            ), null);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordUsage(project.projectId(), eventName, detailsFrom(context));
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordUsageWithContext(eventName, context);
        }
    }

    @Override
    public void recordStats(@Nonnull String eventName, @Nullable String detail) {
        if (contributed) {
            dispatchContribution("stats", Map.of(
                    "eventName", eventName,
                    "details", detailsFrom(detail)
            ), null);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordStats(project.projectId(), eventName, detailsFrom(detail));
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordStats(eventName, detail);
        }
    }

    @Override
    public void recordStatsWithContext(@Nonnull String eventName, @Nullable TelemetryEventContext context) {
        if (contributed) {
            dispatchContribution("stats", Map.of(
                    "eventName", eventName,
                    "details", detailsFrom(context)
            ), null);
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.recordStats(project.projectId(), eventName, detailsFrom(context));
            return;
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            hostProject.recordStatsWithContext(eventName, context);
        }
    }

    void emitStatsHeartbeatNow() {
    }

    @Override
    public void captureExceptionalWorldRemoval(@Nullable World world,
                                               @Nullable RemoveWorldEvent.RemovalReason removalReason) {
        if (world == null || removalReason != RemoveWorldEvent.RemovalReason.EXCEPTIONAL || world.getFailureException() == null) {
            return;
        }
        if (contributed) {
            dispatchContribution("capture_world_removal", Map.of(
                    "worldName", world.getName(),
                    "removalReason", removalReason.name(),
                    "possibleFailureCause", world.getPossibleFailureCause() == null
                            ? ""
                            : world.getPossibleFailureCause().toString()
            ), world.getFailureException());
            return;
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            active.captureExceptionalWorldRemoval(
                    world.getFailureException(),
                    world.getName(),
                    removalReason.name(),
                    world.getPossibleFailureCause() == null ? null : world.getPossibleFailureCause().toString()
            );
        }
    }

    public boolean requestFlush() {
        if (contributed) {
            return Boolean.TRUE.equals(dispatchContribution("flush", Map.of("reason", "manual"), null).get("accepted"));
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            return active.requestFlush(project.projectId());
        }
        TelemetryProjectHandle hostProject = hostProjectHandle();
        if (hostProject != null) {
            return hostProject.requestFlush();
        }
        return false;
    }

    public boolean captureTestReport(@Nullable String detail) {
        if (contributed) {
            return Boolean.TRUE.equals(dispatchContribution(
                    "test_report",
                    detail == null ? Map.of() : Map.of("detail", detail),
                    null
            ).get("accepted"));
        }
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            return active.captureTestReport(project.projectId(), detail);
        }
        if (hostHandle != null) {
            return hostHandle.captureTestReport(project.projectId(), detail);
        }
        return false;
    }

    @Nonnull
    public EmbeddedTelemetryDiagnostics diagnostics() {
        return new EmbeddedTelemetryDiagnostics(
                isEnabled(),
                resolveEndpoint(),
                pendingReports(),
                false,
                disabledReason
        );
    }

    @Nonnull
    @Override
    public TelemetryRuntimeDiagnostics consentDiagnostics() {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            Map<String, Object> activeDiagnostics = active.consentDiagnostics();
            return activeDiagnostics.isEmpty()
                    ? unavailableConsentDiagnostics(active)
                    : TelemetryConsentBridgePayload.diagnosticsFromSummary(activeDiagnostics);
        }
        return localConsentDiagnostics();
    }

    @Nonnull
    private TelemetryRuntimeDiagnostics localConsentDiagnostics() {
        List<TelemetryProjectRegistration> currentProjects = currentConsentProjects();
        ArrayList<TelemetryRuntimeDiagnostics.ProjectDiagnostics> projectDiagnostics = new ArrayList<>(currentProjects.size());
        for (TelemetryProjectRegistration project : currentProjects) {
            projectDiagnostics.add(buildProjectDiagnostics(project));
        }
        TelemetryDataPaths consentPaths = consentDataPaths();
        return new TelemetryRuntimeDiagnostics(
                false,
                consentProjects.size(),
                loadedModCount(),
                commandPendingReports(null),
                false,
                commandLastFlushResult(),
                consentPaths == null || consentPaths.modsDirectory() == null ? null : consentPaths.modsDirectory().toString(),
                List.of(),
                List.copyOf(projectDiagnostics)
        );
    }

    @Nullable
    @Override
    public TelemetryRuntimeDiagnostics.ProjectDiagnostics consentProjectDiagnostics(@Nonnull String projectId) {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (!usesLocalCoordinator(active)) {
            Map<String, Object> activeDiagnostics = active.consentProjectDiagnostics(projectId);
            return activeDiagnostics.isEmpty()
                    ? null
                    : TelemetryConsentBridgePayload.projectDiagnosticsFromSummary(activeDiagnostics);
        }
        TelemetryProjectRegistration project = findConsentProject(projectId);
        return project == null ? null : buildProjectDiagnostics(project);
    }

    @Nonnull
    private TelemetryRuntimeDiagnostics.ProjectDiagnostics buildProjectDiagnostics(
            @Nonnull TelemetryProjectRegistration project) {
        TelemetryRuntimeSettings effectiveSettings = consentSettings();
        CrashReportClient.DeliveryTarget target = effectiveSettings == null ? null : project.resolveDeliveryTarget(effectiveSettings);
        return new TelemetryRuntimeDiagnostics.ProjectDiagnostics(
                project.projectId(),
                project.displayName(),
                commandProjectEnabled(project.projectId()),
                project.hasOverride(),
                project.destinationMode(),
                target == null ? null : target.endpoint(),
                commandPendingReports(project.projectId()),
                project.pluginIdentifier(),
                project.pluginVersion(),
                project.sourcePath() == null ? null : project.sourcePath().toString(),
                project.descriptor().ui().iconTexturePath(),
                project.packagePrefixes(),
                project.runtimeMode(),
                commandCrashEnabled(project),
                commandErrorEnabled(project),
                commandDiagnosticsEnabled(project),
                commandLifecycleEnabled(project),
                commandPerformanceEnabled(project),
                commandUsageEnabled(project),
                commandStatsEnabled(project),
                commandBreadcrumbsEnabled(project),
                supportsCrash(project),
                project.descriptor().events().errors().supported(),
                project.descriptor().diagnostics().supported(),
                project.descriptor().events().lifecycle().supported(),
                project.descriptor().performance().supported(),
                project.descriptor().usage().supported(),
                project.descriptor().stats().supported(),
                project.descriptor().events().breadcrumbs().supported()
        );
    }

    private int loadedModCount() {
        return project == null ? 0 : 1;
    }

    @Nullable
    private TelemetryRuntimeSettings consentSettings() {
        return settings;
    }

    @Nullable
    private TelemetryDataPaths consentDataPaths() {
        return dataPaths;
    }

    int pendingReports() {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active != null) {
            return commandPendingReports(project.projectId());
        }
        return 0;
    }

    @Nonnull
    TelemetryCoreEngine.FlushSummary flushPendingReportsNow(@Nonnull String reason) {
        return new TelemetryCoreEngine.FlushSummary(0, 0, 0, disabledReason);
    }

    @Nonnull
    private String resolveEndpoint() {
        if (settings == null) {
            return "<disabled>";
        }
        CrashReportClient.DeliveryTarget target = project.resolveEventDeliveryTarget(settings);
        if (target == null || target.endpoint() == null || target.endpoint().isBlank()) {
            target = project.resolveDeliveryTarget(settings);
        }
        return target == null || target.endpoint() == null || target.endpoint().isBlank()
                ? "<disabled>"
                : target.endpoint();
    }

    private boolean commandCrashEnabled(@Nonnull TelemetryProjectRegistration project) {
        return project.isCrashTelemetryEnabled();
    }

    private boolean commandErrorEnabled(@Nonnull TelemetryProjectRegistration project) {
        return project.events().errors().enabled();
    }

    private boolean commandDiagnosticsEnabled(@Nonnull TelemetryProjectRegistration project) {
        if (hostHandle != null) {
            return hostHandle.isDiagnosticsEnabled(project.projectId());
        }
        return project.diagnostics().enabled();
    }

    private boolean commandLifecycleEnabled(@Nonnull TelemetryProjectRegistration project) {
        return project.events().lifecycle().enabled();
    }

    private boolean commandPerformanceEnabled(@Nonnull TelemetryProjectRegistration project) {
        return project.performance().enabled();
    }

    private boolean commandUsageEnabled(@Nonnull TelemetryProjectRegistration project) {
        return project.usage().enabled();
    }

    private boolean commandStatsEnabled(@Nonnull TelemetryProjectRegistration project) {
        return project.stats().enabled();
    }

    private boolean commandBreadcrumbsEnabled(@Nonnull TelemetryProjectRegistration project) {
        return project.events().breadcrumbs().enabled();
    }

    @Nullable
    private TelemetryProjectRegistration findConsentProject(@Nonnull String projectId) {
        String normalized = projectId.trim();
        TelemetryProjectRegistration consentProject = null;
        for (TelemetryProjectRegistration project : consentProjects) {
            if (project.projectId().equalsIgnoreCase(normalized)) {
                consentProject = project;
                break;
            }
        }
        return consentProject;
    }

    @Nonnull
    private List<TelemetryProjectRegistration> currentConsentProjects() {
        return consentProjects;
    }

    private boolean usesLocalCoordinator(@Nullable TelemetryCoordinatorBridge active) {
        return active == null;
    }

    @Nonnull
    private static TelemetryRuntimeDiagnostics unavailableConsentDiagnostics(@Nonnull TelemetryCoordinatorBridge active) {
        return new TelemetryRuntimeDiagnostics(
                false,
                0,
                0,
                0,
                false,
                "<unavailable>",
                null,
                List.of("Active telemetry coordinator " + active.providerId() + " does not expose consent diagnostics."),
                List.of()
        );
    }

    private void replaceConsentProject(@Nonnull TelemetryProjectRegistration replacement) {
        ArrayList<TelemetryProjectRegistration> updated = new ArrayList<>(consentProjects.size());
        for (TelemetryProjectRegistration project : consentProjects) {
            updated.add(project.projectId().equalsIgnoreCase(replacement.projectId()) ? replacement : project);
        }
        consentProjects = List.copyOf(updated);
    }

    @Nonnull
    private static TelemetryConsentSnapshot supportedSnapshot(@Nonnull TelemetryProjectRegistration project) {
        return TelemetryConsentCapabilities.supportedSnapshot(project);
    }

    private static boolean supportsCrash(@Nonnull TelemetryProjectRegistration project) {
        return project.descriptor().capture().supportsAnySource();
    }

    @Nonnull
    private static TelemetryConsentSnapshot clampToSupported(@Nonnull TelemetryConsentSnapshot snapshot,
                                                             @Nonnull TelemetryConsentSnapshot supported) {
        return new TelemetryConsentSnapshot(
                snapshot.projectEnabled(),
                supported.crashEnabled() && snapshot.crashEnabled(),
                supported.errorEnabled() && snapshot.errorEnabled(),
                supported.diagnosticsEnabled() && snapshot.diagnosticsEnabled(),
                supported.lifecycleEnabled() && snapshot.lifecycleEnabled(),
                supported.performanceEnabled() && snapshot.performanceEnabled(),
                supported.usageEnabled() && snapshot.usageEnabled(),
                supported.statsEnabled() && snapshot.statsEnabled(),
                supported.breadcrumbsEnabled() && snapshot.breadcrumbsEnabled()
        );
    }

    @Nullable
    private static Path embeddedProjectOverrideFile(@Nonnull TelemetryDataPaths dataPaths,
                                                    @Nonnull TelemetryProjectRegistration project) {
        if (dataPaths.modsDirectory() == null) {
            return null;
        }
        return dataPaths.modsDirectory()
                .resolve(project.pluginIdentifier().trim().replace(':', '_'))
                .resolve("Telemetry")
                .resolve("Settings")
                .resolve("projects")
                .resolve(project.projectId() + ".json");
    }

    @Nonnull
    private static List<TelemetryProjectRegistration> manualReportProjectsFromSummaries(@Nonnull List<Map<String, Object>> summaries) {
        ArrayList<TelemetryProjectRegistration> projects = new ArrayList<>(summaries.size());
        for (Map<String, Object> summary : summaries) {
            TelemetryProjectRegistration project = projectFromSummary(summary);
            if (project != null && project.descriptor().reports().enabled()) {
                projects.add(project);
            }
        }
        return List.copyOf(projects);
    }

    @Nonnull
    private static Map<String, Object> submissionToMap(@Nonnull ManualReportSubmission submission) {
        LinkedHashMap<String, Object> values = new LinkedHashMap<>();
        values.put("kind", submission.kind().key());
        values.put("title", submission.title());
        values.put("description", submission.description());
        putIfPresent(values, "contact", submission.contact());
        values.put("formValues", submission.formValues());
        values.put("includeCurrentServerLog", submission.includeCurrentServerLog());
        values.put("includePreviousServerLog", submission.includePreviousServerLog());
        values.put("includeLoadedModList", submission.includeLoadedModList());
        values.put("includeDiagnostics", submission.includeDiagnostics());
        values.put("allowResolutionUpdates", submission.allowResolutionUpdates());
        return Map.copyOf(values);
    }

    @Nonnull
    private static Map<String, Object> playerContextToMap(@Nullable PlayerReportRuntimeContext playerContext) {
        PlayerReportRuntimeContext safeContext = playerContext == null ? PlayerReportRuntimeContext.UNKNOWN : playerContext;
        LinkedHashMap<String, Object> values = new LinkedHashMap<>();
        values.put("singleplayer", safeContext.singleplayer());
        values.put("onlinePlayerCount", safeContext.onlinePlayerCount());
        putIfPresent(values, "worldName", safeContext.worldName());
        values.put("loadedMods", safeContext.loadedMods().stream()
                .map(EmbeddedTelemetryService::loadedModToMap)
                .toList());
        return Map.copyOf(values);
    }

    @Nonnull
    private static Map<String, Object> loadedModToMap(@Nonnull CrashReportEnvelope.LoadedModMetadata loadedMod) {
        return Map.of(
                "identifier", loadedMod.identifier(),
                "version", loadedMod.version()
        );
    }

    @Nonnull
    private static ManualReportEnvelope.CreateResult manualReportResultFromMap(@Nonnull Map<String, Object> values) {
        List<String> errors = stringList(values.get("validationErrors"));
        if (!Boolean.TRUE.equals(values.get("accepted")) && errors.isEmpty()) {
            String reason = stringValue(values.get("reason"));
            if (reason != null) {
                errors = List.of(reason);
            }
        }
        ManualReportEnvelope envelope = envelopeFrom(values.get("envelopeJson"));
        String followUpToken = stringValue(values.get("followUpToken"));
        if (Boolean.TRUE.equals(values.get("accepted")) && envelope == null && errors.isEmpty()) {
            errors = List.of("coordinator_manual_report_missing_envelope");
        }
        return new ManualReportEnvelope.CreateResult(envelope, errors, followUpToken);
    }

    @Nonnull
    private static List<String> stringList(@Nullable Object value) {
        if (!(value instanceof List<?> rawValues) || rawValues.isEmpty()) {
            return List.of();
        }
        ArrayList<String> values = new ArrayList<>();
        for (Object rawValue : rawValues) {
            String normalized = stringValue(rawValue);
            if (normalized != null) {
                values.add(normalized);
            }
        }
        return List.copyOf(values);
    }

    @Nullable
    private static ManualReportEnvelope envelopeFrom(@Nullable Object value) {
        String rawJson = stringValue(value);
        if (rawJson == null) {
            return null;
        }
        try {
            return ManualReportEnvelope.fromJson(rawJson);
        } catch (RuntimeException ignored) {
            return null;
        }
    }
    @Nonnull
    private static Map<String, Object> detailsFrom(@Nullable String detail) {
        return detail == null || detail.isBlank() ? Map.of() : Map.of("detail", detail);
    }

    @Nonnull
    private static Map<String, Object> detailsFrom(@Nullable TelemetryEventContext context) {
        if (context == null) {
            return Map.of();
        }
        TelemetryEventContext normalized = context.normalize();
        LinkedHashMap<String, Object> details = new LinkedHashMap<>(normalized.details());
        putIfPresent(details, "detail", normalized.detail());
        putIfPresent(details, "severity", normalized.severity());
        putIfPresent(details, "fingerprint", normalized.fingerprint());
        putIfPresent(details, "subsystem", normalized.subsystem());
        putIfPresent(details, "phase", normalized.phase());
        putIfPresent(details, "operation", normalized.operation());
        putIfPresent(details, "target", normalized.target());
        putIfPresent(details, "featureKey", normalized.featureKey());
        putIfPresent(details, "entryPoint", normalized.entryPoint());
        putIfPresent(details, "runtimeSide", normalized.runtimeSide());
        putIfPresent(details, "entityType", normalized.entityType());
        putIfPresent(details, "itemId", normalized.itemId());
        putIfPresent(details, "blockId", normalized.blockId());
        putIfPresent(details, "biomeId", normalized.biomeId());
        putIfPresent(details, "commandName", normalized.commandName());
        putIfPresent(details, "worldName", normalized.worldName());
        return Map.copyOf(details);
    }

    private static void putIfPresent(@Nonnull Map<String, Object> details,
                                     @Nonnull String key,
                                     @Nullable String value) {
        if (value != null && !value.isBlank()) {
            details.put(key, value);
        }
    }

    @Nonnull
    private Map<String, Object> dispatchContribution(@Nonnull String operation,
                                                     @Nonnull Map<String, Object> payload,
                                                     @Nullable Throwable throwable) {
        String token = contributionToken;
        if (!contributed || token == null || shutdown.get()) {
            return Map.of("accepted", false, "reason", "contribution_unavailable");
        }
        Map<String, Object> normalized = Map.copyOf(payload);
        if (!started.get()) {
            if (!isBufferableBeforeStart(operation)) {
                return Map.of("accepted", false, "reason", "not_started");
            }
            synchronized (bufferedOperations) {
                if (bufferedOperations.size() >= MAX_BUFFERED_CONTRIBUTION_OPERATIONS) {
                    bufferedOperations.removeFirst();
                }
                bufferedOperations.addLast(new BufferedOperation(operation, normalized, throwable));
            }
            return Map.of("accepted", true, "buffered", true);
        }
        return TelemetryProjectContributionRegistry.dispatch(token, operation, normalized, throwable);
    }

    private static boolean isBufferableBeforeStart(@Nonnull String operation) {
        return switch (operation.trim().toLowerCase(Locale.ROOT)) {
            case "breadcrumb", "lifecycle", "capture_setup", "diagnostic_bundle" -> true;
            default -> false;
        };
    }

    private void drainContributionBuffer() {
        String token = contributionToken;
        if (!contributed || token == null) {
            return;
        }
        while (true) {
            BufferedOperation operation;
            synchronized (bufferedOperations) {
                operation = bufferedOperations.pollFirst();
            }
            if (operation == null) {
                return;
            }
            TelemetryProjectContributionRegistry.dispatch(
                    token,
                    operation.operation(),
                    operation.payload(),
                    operation.throwable()
            );
        }
    }

    private void reconcileActiveCoordinator() {
        TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
        if (active == null || active.coordinatorProtocolVersion() < TelemetryCoordinatorRegistry.COORDINATOR_PROTOCOL_VERSION) {
            return;
        }
        active.reconcileProjectContributions(
                TelemetryProjectContributionRegistry.revision(),
                TelemetryProjectContributionRegistry.activeContributions()
        );
    }

    @Nonnull
    private static String sha256(@Nonnull String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte part : digest) {
                hex.append(Character.forDigit((part >>> 4) & 0x0f, 16));
                hex.append(Character.forDigit(part & 0x0f, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException impossible) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private record BufferedOperation(@Nonnull String operation,
                                     @Nonnull Map<String, Object> payload,
                                     @Nullable Throwable throwable) {
    }

    private final class ContributionBridge implements TelemetryProjectContributionBridge {
        private final Map<String, Object> candidate;

        private ContributionBridge(@Nonnull String hostPluginIdentifier,
                                    @Nonnull String hostPluginVersion,
                                    @Nonnull String descriptorHash) {
            LinkedHashMap<String, Object> values = new LinkedHashMap<>();
            values.put("abiVersion", TelemetryProjectContributionRegistry.CONTRIBUTION_ABI_VERSION);
            values.put("projectId", project.projectId());
            values.put("logicalPluginIdentifier", project.pluginIdentifier());
            values.put("logicalPluginVersion", project.pluginVersion());
            values.put("origin", hostPluginIdentifier.trim().equals(project.pluginIdentifier().trim())
                    ? TelemetryProjectContributionRegistry.STANDALONE_ORIGIN
                    : TelemetryProjectContributionRegistry.EMBEDDED_ORIGIN);
            values.put("hostPluginIdentifier", hostPluginIdentifier);
            values.put("hostPluginVersion", hostPluginVersion);
            values.put("sourcePath", project.sourcePath() == null
                    ? dataPaths.runtimeRoot().toString()
                    : project.sourcePath().toString());
            values.put("descriptorJson", project.descriptor().toJson());
            values.put("descriptorHash", descriptorHash == null || descriptorHash.isBlank()
                    ? sha256(project.descriptor().toJson())
                    : descriptorHash);
            candidate = Map.copyOf(values);
        }

        @Override
        public int contributionAbiVersion() {
            return TelemetryProjectContributionRegistry.CONTRIBUTION_ABI_VERSION;
        }

        @Nonnull
        @Override
        public Map<String, Object> candidate() {
            return candidate;
        }

        @Nonnull
        @Override
        public Map<String, Object> dispatch(@Nonnull String token,
                                             @Nonnull String operation,
                                             @Nonnull Map<String, Object> payload,
                                             @Nullable Throwable throwable) {
            TelemetryCoordinatorBridge active = TelemetryCoordinatorRegistry.activeBridge();
            if (active == null) {
                return Map.of("accepted", false, "reason", "coordinator_unavailable");
            }
            if ("diagnostic_bundle".equalsIgnoreCase(operation.trim())
                    && !active.isDiagnosticsEnabled(project.projectId())) {
                return Map.of(
                        "accepted", false,
                        "status", "DISABLED",
                        "detail", "diagnostic_telemetry_disabled",
                        "reason", "diagnostic_telemetry_disabled"
                );
            }
            return active.dispatchProjectContribution(token, operation, payload, throwable);
        }
    }

    private final class EmbeddedCommandRuntime implements TelemetryCommandRuntime {
        @Override
        public boolean ownsActiveCoordinator() {
            return EmbeddedTelemetryService.this.ownsActiveCoordinator();
        }

        @Nullable
        @Override
        public String activeCoordinatorProviderId() {
            return EmbeddedTelemetryService.this.activeCoordinatorProviderId();
        }

        @Override
        public int registeredProjectCount() {
            return EmbeddedTelemetryService.this.registeredProjectCount();
        }

        @Nonnull
        @Override
        public List<TelemetryProjectRegistration> projects() {
            return EmbeddedTelemetryService.this.projects();
        }

        @Nullable
        @Override
        public TelemetryProjectRegistration findProject(@Nonnull String projectId) {
            return EmbeddedTelemetryService.this.findProject(projectId);
        }

        @Nonnull
        @Override
        public TelemetryRuntimeDiagnostics diagnostics() {
            return EmbeddedTelemetryService.this.consentDiagnostics();
        }

        @Nullable
        @Override
        public TelemetryRuntimeDiagnostics.ProjectDiagnostics projectDiagnostics(@Nonnull String projectId) {
            return EmbeddedTelemetryService.this.projectDiagnostics(projectId);
        }

        @Override
        public int pendingReports(@Nullable String projectId) {
            return EmbeddedTelemetryService.this.pendingReports(projectId);
        }

        @Nonnull
        @Override
        public String lastFlushResult() {
            return EmbeddedTelemetryService.this.lastFlushResult();
        }

        @Override
        public boolean requestFlush(@Nullable String projectId) {
            return EmbeddedTelemetryService.this.requestFlush(projectId);
        }

        @Nonnull
        @Override
        public TelemetryServerVerificationResult requestServerVerification() {
            return EmbeddedTelemetryService.this.requestServerVerification();
        }

        @Nonnull
        @Override
        public TelemetryServerVerificationResult requestServerVerification(@Nullable String claimToken) {
            return EmbeddedTelemetryService.this.requestServerVerification(claimToken);
        }

        @Override
        public boolean captureTestReport(@Nonnull String projectId, @Nullable String detail) {
            return EmbeddedTelemetryService.this.captureTestReport(projectId, detail);
        }

        @Nonnull
        @Override
        public List<TelemetryProjectRegistration> unreviewedConsentProjects() {
            return EmbeddedTelemetryService.this.unreviewedConsentProjects();
        }

        @Override
        public boolean applyConsent(@Nonnull String projectId, @Nonnull TelemetryConsentSnapshot snapshot) {
            return EmbeddedTelemetryService.this.applyConsent(projectId, snapshot);
        }

        @Override
        public boolean markConsentReviewed(@Nonnull String projectId) {
            return EmbeddedTelemetryService.this.markConsentReviewed(projectId);
        }

        @Override
        public boolean openConsentPage(@Nonnull Ref<EntityStore> playerEntityRef,
                                       @Nonnull Store<EntityStore> store,
                                       @Nonnull PlayerRef playerRef,
                                       boolean firstRun) {
            return EmbeddedTelemetryService.this.openConsentPage(playerEntityRef, store, playerRef, firstRun);
        }

        @Override
        public boolean openReportPage(@Nonnull String projectId,
                                      @Nonnull Ref<EntityStore> playerEntityRef,
                                      @Nonnull Store<EntityStore> store,
                                      @Nonnull PlayerRef playerRef,
                                      @Nonnull TelemetryReportOpenRequest request) {
            return EmbeddedTelemetryService.this.openReportPage(projectId, playerEntityRef, store, playerRef, request);
        }

        @Nonnull
        @Override
        public List<TelemetryProjectRegistration> manualReportProjects() {
            return EmbeddedTelemetryService.this.manualReportProjects();
        }

        @Nullable
        @Override
        public TelemetryProjectRegistration findManualReportProject(@Nonnull String projectId) {
            return EmbeddedTelemetryService.this.findManualReportProject(projectId);
        }

        @Nonnull
        @Override
        public TelemetryRuntimeSettings.ManualReportSettings manualReportSettings() {
            return EmbeddedTelemetryService.this.manualReportSettings();
        }

        @Nonnull
        @Override
        public PlayerReportRuntimeContext currentPlayerReportRuntimeContext() {
            return EmbeddedTelemetryService.this.currentPlayerReportRuntimeContext();
        }

        @Nonnull
        @Override
        public ManualReportEnvelope.CreateResult submitManualReport(@Nonnull String projectId,
                                                                    @Nonnull ManualReportSubmission submission,
                                                                    @Nullable PlayerReportRuntimeContext playerContext) {
            return EmbeddedTelemetryService.this.submitManualReport(projectId, submission, playerContext);
        }

        @Nonnull
        @Override
        public String manualReportReceiptStatus(@Nonnull String reportId) {
            return EmbeddedTelemetryService.this.manualReportReceiptStatus(reportId);
        }

        @Nonnull
        @Override
        public List<ManualReportEnvelope> manualReportsForReview(int maxReportsPerProject) {
            return EmbeddedTelemetryService.this.manualReportsForReview(maxReportsPerProject);
        }

        @Override
        public boolean approveManualReport(@Nonnull String reportId) {
            return EmbeddedTelemetryService.this.approveManualReport(reportId);
        }

        @Override
        public boolean rejectManualReport(@Nonnull String reportId) {
            return EmbeddedTelemetryService.this.rejectManualReport(reportId);
        }

        @Nonnull
        @Override
        public List<String> submittedManualReportAuditLines(int maxLines) {
            return EmbeddedTelemetryService.this.submittedManualReportAuditLines(maxLines);
        }
    }

    @Nonnull
    private static TelemetryProjectDescriptor descriptorFromSummary(@Nonnull Map<String, Object> summary,
                                                                    @Nonnull String projectId,
                                                                    @Nonnull String displayName,
                                                                    @Nonnull String runtimeMode) {
        String descriptorJson = stringValue(summary.get("descriptorJson"));
        if (descriptorJson != null) {
            try {
                return TelemetryProjectDescriptor.fromJson(descriptorJson, null);
            } catch (RuntimeException ignored) {
            }
        }
        String reports = Boolean.TRUE.equals(summary.get("manualReportsEnabled"))
                ? ",\"reports\":{\"enabled\":true}"
                : "";
        return TelemetryProjectDescriptor.fromJson(
                "{\"projectId\":\"" + escapeJson(projectId)
                        + "\",\"displayName\":\"" + escapeJson(displayName)
                        + "\",\"runtimeMode\":\"" + escapeJson(runtimeMode) + "\"" + reports + "}",
                null
        );
    }

    @Nullable
    private static TelemetryProjectRegistration projectFromSummary(@Nonnull Map<String, Object> summary) {
        String projectId = stringValue(summary.get("projectId"));
        if (projectId == null) {
            return null;
        }
        String displayName = firstNonBlank(stringValue(summary.get("displayName")), projectId);
        String runtimeMode = firstNonBlank(
                stringValue(summary.get("runtimeMode")),
                TelemetryProjectDescriptor.RUNTIME_MODE_DEPENDENCY
        );
        String pluginIdentifier = firstNonBlank(stringValue(summary.get("pluginIdentifier")), "unknown:unknown");
        String pluginVersion = firstNonBlank(stringValue(summary.get("pluginVersion")), "unknown");
        TelemetryProjectDescriptor descriptor = descriptorFromSummary(summary, projectId, displayName, runtimeMode);
        return new TelemetryProjectRegistration(
                descriptor,
                pluginIdentifier,
                pluginVersion,
                pathValue(summary.get("sourcePath"))
        );
    }

    @Nonnull
    private static List<TelemetryProjectRegistration> projectsFromSummaries(@Nonnull List<Map<String, Object>> summaries) {
        if (summaries.isEmpty()) {
            return List.of();
        }
        ArrayList<TelemetryProjectRegistration> projects = new ArrayList<>(summaries.size());
        for (Map<String, Object> summary : summaries) {
            TelemetryProjectRegistration project = projectFromSummary(summary);
            if (project != null) {
                projects.add(project);
            }
        }
        return List.copyOf(projects);
    }

    @Nonnull
    private static List<Map<String, Object>> activeProjects(@Nonnull TelemetryCoordinatorBridge active) {
        LinkedHashMap<String, Map<String, Object>> projects = new LinkedHashMap<>();
        for (Map<String, Object> summary : active.projectSummaries()) {
            putProjectSummary(projects, summary);
        }
        Object rawProjects = active.consentDiagnostics().get("projects");
        if (rawProjects instanceof List<?> rawList) {
            for (Object rawProject : rawList) {
                if (rawProject instanceof Map<?, ?> project) {
                    putProjectSummary(projects, stringObjectMap(project));
                }
            }
        }
        return List.copyOf(projects.values());
    }

    private static void putProjectSummary(@Nonnull LinkedHashMap<String, Map<String, Object>> projects,
                                          @Nonnull Map<String, Object> summary) {
        String projectId = stringValue(summary.get("projectId"));
        if (projectId != null) {
            projects.putIfAbsent(projectId.toLowerCase(Locale.ROOT), summary);
        }
    }

    @Nullable
    private static String stringValue(@Nullable Object value) {
        if (value == null) {
            return null;
        }
        String normalized = value.toString().trim();
        return normalized.isBlank() ? null : normalized;
    }

    @Nonnull
    private static String firstNonBlank(@Nullable String value, @Nonnull String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    @Nonnull
    private static Map<String, Object> stringObjectMap(@Nonnull Map<?, ?> source) {
        LinkedHashMap<String, Object> values = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (entry == null || entry.getKey() == null) {
                continue;
            }
            values.put(entry.getKey().toString(), entry.getValue());
        }
        return Map.copyOf(values);
    }

    @Nullable
    private static Path pathValue(@Nullable Object value) {
        String normalized = stringValue(value);
        if (normalized == null) {
            return null;
        }
        try {
            return Path.of(normalized);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    @Nonnull
    private static String escapeJson(@Nonnull String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    @Nonnull
    private static TelemetryProjectRegistration nullRegistration(@Nonnull String projectId,
                                                                 @Nonnull String displayName) {
        return new TelemetryProjectRegistration(
                new com.alechilles.beacon.project.TelemetryProjectDescriptor(
                        1,
                        projectId,
                        displayName,
                        com.alechilles.beacon.project.TelemetryProjectDescriptor.RUNTIME_MODE_EMBEDDED,
                        List.of(),
                        List.of(),
                        new com.alechilles.beacon.project.TelemetryProjectDescriptor.CaptureOptions(false, false, false, false),
                        com.alechilles.beacon.project.TelemetryProjectDescriptor.EventOptions.defaults(),
                        new com.alechilles.beacon.project.TelemetryProjectDescriptor.PerformanceOptions(false, 1.0d, 100, java.util.Map.of()),
                        new com.alechilles.beacon.project.TelemetryProjectDescriptor.UsageOptions(false, java.util.List.of(), java.util.Map.of()),
                        new com.alechilles.beacon.project.TelemetryProjectDescriptor.StatsOptions(false, java.util.List.of(), java.util.Map.of()),
                        new com.alechilles.beacon.project.TelemetryProjectDescriptor.UiOptions(null),
                        new com.alechilles.beacon.project.TelemetryProjectDescriptor.ManualReportOptions(
                                false,
                                new com.alechilles.beacon.project.TelemetryProjectDescriptor.ManualReportForm(false, java.util.List.of()),
                                new com.alechilles.beacon.project.TelemetryProjectDescriptor.ManualReportForm(false, java.util.List.of()),
                                new com.alechilles.beacon.project.TelemetryProjectDescriptor.ManualReportAttachmentOptions(false, false, 262144),
                                new com.alechilles.beacon.project.TelemetryProjectDescriptor.ManualReportContactOptions(false, 160),
                                new com.alechilles.beacon.project.TelemetryProjectDescriptor.ManualReportResolutionOptions(false)
                        ),
                        new com.alechilles.beacon.project.TelemetryProjectDescriptor.Defaults(false, "hosted"),
                        new com.alechilles.beacon.project.TelemetryProjectDescriptor.HostedDestination(null, null, null, java.util.Map.of()),
                        new com.alechilles.beacon.project.TelemetryProjectDescriptor.CustomEndpoint(null, null, java.util.Map.of())
                ),
                "unknown",
                "unknown",
                null
        );
    }
}
