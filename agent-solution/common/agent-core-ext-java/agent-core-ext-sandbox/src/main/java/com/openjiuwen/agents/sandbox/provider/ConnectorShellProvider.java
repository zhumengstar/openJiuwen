/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.provider;

import com.openjiuwen.agents.sandbox.fallback.ShellQuote;
import com.openjiuwen.agents.sandbox.spi.Capability;
import com.openjiuwen.agents.sandbox.spi.CommandOutput;
import com.openjiuwen.agents.sandbox.spi.CommandSpec;
import com.openjiuwen.agents.sandbox.spi.OutputChunk;
import com.openjiuwen.agents.sandbox.spi.SandboxConnector;
import com.openjiuwen.agents.sandbox.support.Outputs;
import com.openjiuwen.agents.sandbox.support.Publishers;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdBackgroundData;
import com.openjiuwen.core.sysop.result.ExecuteCmdBackgroundResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdChunkData;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.result.ExecuteCmdStreamResult;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.providers.BaseShellProvider;

import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

/**
 * Shell provider shared by every registered sandbox type.
 *
 * <p>Core creates it reflectively through the {@code (SandboxEndpoint, SandboxGatewayConfig)} constructor and
 * dispatches by method and parameter name. Every failure becomes an error result; a non-zero exit code stays a
 * success carrying the exit code. Commands run with POSIX {@code sh} semantics; {@code shellType} is ignored.</p>
 *
 * @since 0.1.3
 */
public class ConnectorShellProvider extends BaseShellProvider {
    private static final int BACKGROUND_SPAWN_TIMEOUT_SECONDS = 30;

    private final ConnectorBinding binding;

    /**
     * Creates the provider for one sandbox. Does not contact the sandbox.
     *
     * @param endpoint endpoint returned by the connect launcher
     * @param config gateway configuration of the sandbox card
     */
    public ConnectorShellProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
        super(endpoint, config);
        this.binding = new ConnectorBinding(endpoint, config);
    }

    @Override
    public CompletableFuture<ExecuteCmdResult> executeCmd(String command, String cwd, Integer timeoutSeconds,
            Map<String, String> environment, Map<String, Object> options) {
        if (command == null || command.isBlank()) {
            return CompletableFuture.completedFuture(ResultMapper.shellError("execute_cmd",
                    "command can not be empty", ExecuteCmdResult.class, null));
        }
        int timeout = effectiveTimeout(timeoutSeconds);
        CommandSpec spec = new CommandSpec(command, cwd, timeout, environment);
        return binding.call(connector -> connector.exec(spec)).handle((output, error) -> error == null
                ? ResultMapper.commandResult(command, cwd, output, timeout)
                : ResultMapper.shellError("execute_cmd", ResultMapper.describe(error), ExecuteCmdResult.class,
                null));
    }

    @Override
    public Flow.Publisher<ExecuteCmdStreamResult> executeCmdStream(String command, String cwd,
            Integer timeoutSeconds, Map<String, String> environment, Map<String, Object> options) {
        if (command == null || command.isBlank()) {
            return Publishers.fromList(List.of(new CmdSink().error("command can not be empty", 0)));
        }
        CommandSpec spec = new CommandSpec(command, cwd, effectiveTimeout(timeoutSeconds), environment);
        return Publishers.emit(emitter -> ChunkStreams.pump(chunkSource(spec), emitter, new CmdSink()));
    }

    /**
     * Starts a detached command. Declared here because core dispatches {@code executeCmdBackground} to providers
     * although {@link BaseShellProvider} does not define it.
     *
     * @param command shell command
     * @param cwd working directory, may be {@code null}
     * @param environment extra environment variables, may be {@code null}
     * @param grace grace period requested by the caller; not supported by connectors and ignored
     * @param shellType shell type requested by the caller; commands always run with POSIX {@code sh}
     * @return background result; {@code pid} is set when the sandbox reports a numeric identifier
     */
    public CompletableFuture<ExecuteCmdBackgroundResult> executeCmdBackground(String command, String cwd,
            Map<String, String> environment, double grace, String shellType) {
        if (command == null || command.isBlank()) {
            return CompletableFuture.completedFuture(ResultMapper.shellError("execute_cmd_background",
                    "command can not be empty", ExecuteCmdBackgroundResult.class, null));
        }
        CommandSpec spec = new CommandSpec(command, cwd, BACKGROUND_SPAWN_TIMEOUT_SECONDS, environment);
        return binding.call(connector -> startBackground(connector, spec)).handle((taskId, error) -> error == null
                ? ResultMapper.success(ExecuteCmdBackgroundResult::new, backgroundData(command, cwd, taskId,
                        shellType))
                : ResultMapper.shellError("execute_cmd_background", ResultMapper.describe(error),
                        ExecuteCmdBackgroundResult.class, null));
    }

    private Flow.Publisher<OutputChunk> chunkSource(CommandSpec spec) {
        CompletableFuture<Flow.Publisher<OutputChunk>> source = binding.call(connector -> {
            if (connector.capabilities().contains(Capability.EXEC_STREAM)) {
                return CompletableFuture.completedFuture(connector.execStream(spec));
            }
            return connector.exec(spec).thenApply(output -> wholeOutput(output, spec.timeoutSeconds()));
        });
        return subscriber -> source.whenComplete((publisher, error) -> {
            Flow.Publisher<OutputChunk> effective = error == null ? publisher : Publishers.failed(error);
            effective.subscribe(subscriber);
        });
    }

    private static Flow.Publisher<OutputChunk> wholeOutput(CommandOutput output, int timeoutSeconds) {
        if (output.timedOut()) {
            return Publishers.fromList(List.of(
                    new OutputChunk(OutputChunk.Kind.ERROR, ResultMapper.timeoutMessage(timeoutSeconds), null)));
        }
        return Publishers.fromList(Outputs.splitLines(output));
    }

    private static CompletableFuture<String> startBackground(SandboxConnector connector, CommandSpec spec) {
        if (connector.capabilities().contains(Capability.EXEC_BACKGROUND)) {
            return connector.execBackground(spec);
        }
        String detached = "nohup sh -c " + ShellQuote.quote(spec.command()) + " > /dev/null 2>&1 & echo $!";
        return connector.exec(new CommandSpec(detached, spec.cwd(), spec.timeoutSeconds(), spec.env()))
                .thenApply(output -> output.stdout().trim());
    }

    private static ExecuteCmdBackgroundData backgroundData(String command, String cwd, String taskId,
            String shellType) {
        ExecuteCmdBackgroundData.ExecuteCmdBackgroundDataBuilder builder = ExecuteCmdBackgroundData.builder()
                .command(command)
                .cwd(cwd == null ? "." : cwd)
                .shellType(shellType);
        parsePid(taskId).ifPresent(pid -> builder.pid(pid));
        return builder.build();
    }

    private static OptionalInt parsePid(String taskId) {
        try {
            return taskId == null || taskId.isBlank() ? OptionalInt.empty() : OptionalInt.of(
                    Integer.parseInt(taskId.trim()));
        } catch (NumberFormatException ex) {
            return OptionalInt.empty();
        }
    }

    static int effectiveTimeout(Integer timeoutSeconds) {
        return timeoutSeconds == null || timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds;
    }

    private static final class CmdSink implements ChunkStreams.Sink<ExecuteCmdStreamResult> {
        @Override
        public ExecuteCmdStreamResult output(String text, String type, int chunkIndex) {
            ExecuteCmdStreamResult result = ResultMapper.success(ExecuteCmdStreamResult::new,
                    ExecuteCmdChunkData.builder().text(text).type(type).chunkIndex(chunkIndex).build());
            result.setMessage("Get " + type + " stream successfully");
            return result;
        }

        @Override
        public ExecuteCmdStreamResult finish(int exitCode, int chunkIndex) {
            ExecuteCmdStreamResult result = ResultMapper.success(ExecuteCmdStreamResult::new,
                    ExecuteCmdChunkData.builder().chunkIndex(chunkIndex).exitCode(exitCode).build());
            result.setMessage("Command executed successfully");
            return result;
        }

        @Override
        public ExecuteCmdStreamResult error(String reason, int chunkIndex) {
            return ResultMapper.shellError("execute_cmd_stream", reason, ExecuteCmdStreamResult.class,
                    ExecuteCmdChunkData.builder().chunkIndex(chunkIndex).exitCode(-1).build());
        }
    }
}
