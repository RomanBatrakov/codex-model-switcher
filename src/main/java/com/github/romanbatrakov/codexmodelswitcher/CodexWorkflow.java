package com.github.romanbatrakov.codexmodelswitcher;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.Project;
import com.intellij.terminal.ui.TerminalWidget;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Top-level entry points for every user-triggered action: switching a model
 * preset, opening a new or existing chat, and launching a custom profile.
 * Each of these lazily ensures the local app server is reachable first (see
 * {@link #ensureServerReady(Project)}) except {@link #launchProfile}, which
 * is a standalone CLI invocation that never talks to the app server.
 */
final class CodexWorkflow {
    private CodexWorkflow() {
    }

    static void startServer(Project project) {
        ensureServerReady(project).whenComplete((ignored, error) -> {
            if (error != null) {
                CodexNotifications.error(project, "Could not connect to the Codex server", serverErrorMessage(error));
            }
        });
    }

    /** Called on the UI thread (tool window card, Tools menu, Ctrl+digit). */
    static void switchModel(Project project, ModelPreset preset) {
        CodexAppServerClient client = CodexAppServerClient.getInstance(project);
        // Resolve "the active chat" right now, on the UI thread: it reads the
        // Terminal tool window's Swing state, and it should be the tab that
        // was active when the user clicked -- not whichever one is active by
        // the time the server answers.
        String activeThreadId = null;
        if (CodexModelSwitcherSettings.getInstance().activeChatOnly()) {
            activeThreadId = client.activeThreadId();
            if (activeThreadId == null) {
                CodexNotifications.error(project, "Model was not changed",
                        "Could not determine the active chat. Click into a chat tab opened via this plugin, then try again.");
                return;
            }
        }
        String threadId = activeThreadId;
        ensureServerReady(project)
                .thenCompose(ignored -> threadId != null
                        ? client.updateThreadSettings(threadId, preset)
                        : client.updateAllThreadSettings(preset))
                .thenRun(() -> CodexModelSwitcherSettings.getInstance().setLastPresetId(preset.id()))
                .whenComplete((ignored, error) -> {
                    if (error != null) {
                        CodexNotifications.error(project, "Model was not changed", CodexUtils.userMessage(error));
                    }
                });
    }

    static void startNewChat(Project project) {
        String directory = project.getBasePath() == null ? System.getProperty("user.dir") : project.getBasePath();
        ModelPreset preset = ModelPreset.forId(CodexModelSwitcherSettings.getInstance().lastPresetId());
        ensureServerReady(project).thenCompose(ignored -> connection(project)).whenComplete((connection, error) -> {
            if (error != null) {
                CodexNotifications.error(project, "Could not create a new chat", CodexUtils.userMessage(error));
                return;
            }
            ApplicationManager.getApplication().invokeLater(
                    () -> openNewChatInTerminal(project, directory, preset, connection));
        });
    }

    static void chooseAndOpenChat(Project project) {
        ensureServerReady(project)
                .thenCompose(ignored -> CodexAppServerClient.getInstance(project).listThreads())
                .whenComplete((threads, error) -> {
                    if (error != null) {
                        CodexNotifications.error(project, "No connection to Codex", serverErrorMessage(error));
                        return;
                    }
                    ApplicationManager.getApplication().invokeLater(() -> showChatPicker(project, threads));
                });
    }

    private static void showChatPicker(Project project, List<CodexThread> threads) {
        CodexModelSwitcherSettings settings = CodexModelSwitcherSettings.getInstance();
        ChooseCodexThreadDialog dialog = new ChooseCodexThreadDialog(
                project,
                threads,
                settings.lastThreadId(),
                () -> CodexAppServerClient.getInstance(project).listThreads());
        if (!dialog.showAndGet()) {
            return;
        }
        CodexThread thread = dialog.selectedThread();
        if (thread != null) {
            settings.setLastThreadId(thread.id());
            // Looked up after the pick, so a server restarted while the dialog
            // was open is still found -- and off the UI thread, see connection().
            connection(project).whenComplete((connection, error) -> {
                if (error != null) {
                    CodexNotifications.error(project, "Could not open the chat in a terminal",
                            CodexUtils.userMessage(error));
                    return;
                }
                ApplicationManager.getApplication().invokeLater(() -> openChatInTerminal(project, thread, connection));
            });
        }
    }

    /** Where this project's server listens and its token file (null for an unauthenticated server). */
    private record Connection(URI endpoint, Path tokenFile) {
    }

    /**
     * Reads the server's address and token file on a pooled thread: both take
     * the CodexServerStarter lock, which a server start can hold for seconds,
     * and the token lookup may run lsof -- neither belongs on the UI thread.
     */
    private static CompletableFuture<Connection> connection(Project project) {
        CodexServerStarter starter = CodexServerStarter.getInstance(project);
        return CompletableFuture.supplyAsync(() -> new Connection(starter.resolvedEndpoint(), starter.authTokenFile()),
                AppExecutorUtil.getAppExecutorService());
    }

    static ModelPreset.PresetId lastPresetId() {
        return CodexModelSwitcherSettings.getInstance().lastPresetId();
    }

    /**
     * Starting the terminal command only means that IntelliJ accepted it. The
     * app server needs a moment before it accepts a WebSocket, so the real
     * protocol connection is retried before a model update begins.
     */
    private static CompletableFuture<Void> ensureServerReady(Project project) {
        // Start on a pooled thread: connecting can read the server's token
        // and, after a plugin reload, look it up via lsof -- never on the UI thread.
        return CompletableFuture.supplyAsync(() -> CodexAppServerClient.getInstance(project).connect(),
                        AppExecutorUtil.getAppExecutorService())
                .thenCompose(Function.identity())
                .handle((ignored, error) -> error == null
                        ? CompletableFuture.<Void>completedFuture(null)
                        // Shared with any other action started meanwhile, including
                        // the wait, so nobody starts a second server while the first boots.
                        : CodexServerStarter.getInstance(project).startOnce(() -> startServerTerminal(project)
                                .thenCompose(ignoredAgain -> waitForServer(project, 16))))
                .thenCompose(Function.identity());
    }

    /**
     * Port probes, lsof and token files run on a pooled thread; only the
     * terminal tab itself is created on the UI thread.
     */
    private static CompletableFuture<Void> startServerTerminal(Project project) {
        CodexServerStarter starter = CodexServerStarter.getInstance(project);
        return CompletableFuture.supplyAsync(() -> {
                    try {
                        return starter.prepareStart();
                    } catch (IOException error) {
                        throw new CompletionException(error);
                    }
                }, AppExecutorUtil.getAppExecutorService())
                .thenCompose(launch -> {
                    CompletableFuture<Void> terminalCreated = new CompletableFuture<>();
                    // No expiry condition here: a skipped runnable would leave this
                    // future -- and every action waiting on it -- pending forever.
                    ApplicationManager.getApplication().invokeLater(() -> {
                        if (project.isDisposed()) {
                            starter.discard(launch);
                            terminalCreated.completeExceptionally(
                                    new CancellationException("The project was closed."));
                            return;
                        }
                        try {
                            starter.openServerTerminal(launch);
                            terminalCreated.complete(null);
                        } catch (Throwable error) {
                            terminalCreated.completeExceptionally(error);
                        }
                    });
                    return terminalCreated;
                });
    }

    private static CompletableFuture<Void> waitForServer(Project project, int attemptsLeft) {
        return CodexAppServerClient.getInstance(project).connect()
                .handle((ignored, error) -> {
                    if (error == null) {
                        return CompletableFuture.<Void>completedFuture(null);
                    }
                    if (attemptsLeft <= 1) {
                        return CompletableFuture.<Void>failedFuture(error);
                    }
                    return CompletableFuture.runAsync(
                                    () -> { },
                                    CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS)
                            )
                            .thenCompose(_ -> waitForServer(project, attemptsLeft - 1));
                })
                .thenCompose(Function.identity());
    }

    private static void openChatInTerminal(Project project, CodexThread thread, Connection connection) {
        if (thread == null || !CodexThread.isValidId(thread.id())) {
            CodexNotifications.error(project, "Invalid chat identifier", "The plugin refused to open a chat with an unknown identifier.");
            return;
        }
        try {
            URI endpoint = requireEndpoint(connection);
            String directory = project.getBasePath() == null ? System.getProperty("user.dir") : project.getBasePath();
            String command = authEnvironmentPrefix(connection) + CodexUtils.shellQuote(CodexUtils.codexExecutable().toString())
                    + " --remote " + CodexUtils.shellQuote(endpoint.toString())
                    + remoteAuthOption(connection)
                    + " resume " + CodexUtils.shellQuote(thread.id());
            TerminalWidget terminal = CodexUtils.openTerminalSession(project, directory, "Codex — " + thread.shortId());
            CodexAppServerClient.getInstance(project).trackResumedChat(terminal, thread.id());
            terminal.sendCommandToExecute(command);
        } catch (IOException error) {
            CodexNotifications.error(project, "Could not open the chat in a terminal", CodexUtils.userMessage(error));
        }
    }

    private static void openNewChatInTerminal(Project project, String directory, ModelPreset preset,
                                              Connection connection) {
        try {
            URI endpoint = requireEndpoint(connection);
            ModelPreset.requireModel(preset.model());
            ModelPreset.requireEffort(preset.model(), preset.effort());
            String command = authEnvironmentPrefix(connection) + CodexUtils.shellQuote(CodexUtils.codexExecutable().toString())
                    + " --remote " + CodexUtils.shellQuote(endpoint.toString())
                    + remoteAuthOption(connection)
                    + " --model " + CodexUtils.shellQuote(preset.model())
                    + " -c " + CodexUtils.shellQuote("model_reasoning_effort=\"" + preset.effort() + "\"");
            TerminalWidget terminal = CodexUtils.openTerminalSession(project, directory, "Codex — new chat");
            CodexAppServerClient.getInstance(project).trackPendingNewChat(terminal);
            terminal.sendCommandToExecute(command);
        } catch (IOException error) {
            CodexNotifications.error(project, "Could not open a new chat", CodexUtils.userMessage(error));
        }
    }

    static void launchProfile(Project project, LaunchProfile profile) {
        try {
            LaunchProfile.requireName(profile.name);
            LaunchProfile.requireArguments(profile.arguments);
            String directory = project.getBasePath() == null ? System.getProperty("user.dir") : project.getBasePath();
            StringBuilder command = new StringBuilder(CodexUtils.shellQuote(CodexUtils.codexExecutable().toString()));
            for (String token : CodexUtils.tokenizeArguments(profile.arguments)) {
                command.append(' ').append(CodexUtils.shellQuote(token));
            }
            TerminalWidget terminal = CodexUtils.openTerminalSession(project, directory, "Codex — " + profile.name);
            terminal.sendCommandToExecute(command.toString());
        } catch (IOException error) {
            CodexNotifications.error(project, "Could not launch the profile", CodexUtils.userMessage(error));
        }
    }

    /** The resolved address of this project's own app server; ensureServerReady must have already succeeded. */
    private static URI requireEndpoint(Connection connection) throws IOException {
        if (connection.endpoint() == null) {
            throw new IOException("The Codex app server has not been started for this project yet.");
        }
        return connection.endpoint();
    }

    private static String authEnvironmentPrefix(Connection connection) {
        if (connection.tokenFile() == null) {
            return "";
        }
        return CodexServerStarter.AUTH_TOKEN_ENV
                + "=\"$(/bin/cat " + CodexUtils.shellQuote(connection.tokenFile().toString()) + ")\" ";
    }

    private static String remoteAuthOption(Connection connection) {
        return connection.tokenFile() == null
                ? ""
                : " --remote-auth-token-env " + CodexServerStarter.AUTH_TOKEN_ENV;
    }

    private static String serverErrorMessage(Throwable error) {
        return "The Codex server did not become available within a few seconds. Open the \"Codex Server\" tab "
                + "at the bottom of the IDE to see the exact startup error. Technical reason: " + CodexUtils.userMessage(error);
    }
}
