/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.provider;

import com.openjiuwen.agents.sandbox.fallback.ShellFallback;
import com.openjiuwen.agents.sandbox.spi.Capability;
import com.openjiuwen.agents.sandbox.spi.CodeSpec;
import com.openjiuwen.agents.sandbox.spi.CommandOutput;
import com.openjiuwen.agents.sandbox.spi.OutputChunk;
import com.openjiuwen.agents.sandbox.spi.SandboxConnector;
import com.openjiuwen.agents.sandbox.support.Outputs;
import com.openjiuwen.agents.sandbox.support.Publishers;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCodeChunkData;
import com.openjiuwen.core.sysop.result.ExecuteCodeData;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;
import com.openjiuwen.core.sysop.result.ExecuteCodeStreamResult;
import com.openjiuwen.core.sysop.sandbox.gateway.SandboxEndpoint;
import com.openjiuwen.core.sysop.sandbox.providers.BaseCodeProvider;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

/**
 * Code provider shared by every registered sandbox type.
 *
 * <p>Uses the connector's native interpreter when {@link Capability#RUN_CODE} is declared; otherwise writes the
 * code to a temporary file, runs it with the configured interpreter ({@code extra_params.interpreters}, default
 * {@code python3} / {@code node} / {@code bash}) and deletes it. Every framework failure becomes an error result
 * with code 199005; a non-zero exit code stays a success.</p>
 *
 * @since 0.1.3
 */
public class ConnectorCodeProvider extends BaseCodeProvider {
    private final ConnectorBinding binding;

    /**
     * Creates the provider for one sandbox. Does not contact the sandbox.
     *
     * @param endpoint endpoint returned by the connect launcher
     * @param config gateway configuration of the sandbox card
     */
    public ConnectorCodeProvider(SandboxEndpoint endpoint, SandboxGatewayConfig config) {
        super(endpoint, config);
        this.binding = new ConnectorBinding(endpoint, config);
    }

    @Override
    public CompletableFuture<ExecuteCodeResult> executeCode(String code, String language, int timeoutSeconds,
            Map<String, String> environment, String cwd, Map<String, Object> options) {
        String effectiveLanguage = language == null || language.isBlank() ? DEFAULT_LANGUAGE : language;
        if (code == null || code.isBlank()) {
            return CompletableFuture.completedFuture(ResultMapper.codeError("execute_code", "code can not be empty",
                    ExecuteCodeResult.class, codeData(code, effectiveLanguage, null)));
        }
        int timeout = timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_TIMEOUT_SECONDS;
        CodeSpec spec = new CodeSpec(code, effectiveLanguage, timeout, environment, cwd);
        return binding.call(connector -> run(connector, spec)).handle((output, error) -> {
            if (error != null) {
                return ResultMapper.codeError("execute_code", ResultMapper.describe(error), ExecuteCodeResult.class,
                        codeData(code, effectiveLanguage, null));
            }
            ExecuteCodeData data = codeData(code, effectiveLanguage, output);
            if (output.timedOut()) {
                return ResultMapper.codeError("execute_code", ResultMapper.timeoutMessage(timeout),
                        ExecuteCodeResult.class, data);
            }
            ExecuteCodeResult result = ResultMapper.success(ExecuteCodeResult::new, data);
            result.setMessage("Code executed successfully");
            return result;
        });
    }

    @Override
    public Flow.Publisher<ExecuteCodeStreamResult> executeCodeStream(String code, String language,
            int timeoutSeconds, Map<String, String> environment, String cwd, Map<String, Object> options) {
        if (code == null || code.isBlank()) {
            return Publishers.fromList(List.of(new CodeSink().error("code can not be empty", 0)));
        }
        String effectiveLanguage = language == null || language.isBlank() ? DEFAULT_LANGUAGE : language;
        int timeout = timeoutSeconds > 0 ? timeoutSeconds : DEFAULT_TIMEOUT_SECONDS;
        CodeSpec spec = new CodeSpec(code, effectiveLanguage, timeout, environment, cwd);
        return Publishers.emit(emitter -> ChunkStreams.pump(chunkSource(spec), emitter, new CodeSink()));
    }

    private CompletableFuture<CommandOutput> run(SandboxConnector connector, CodeSpec spec) {
        if (connector.capabilities().contains(Capability.RUN_CODE)) {
            return Publishers.collect(connector.runCode(spec)).thenApply(chunks -> Outputs.aggregate(chunks, false));
        }
        return ShellFallback.prepareCode(connector, spec, binding.interpreters()).thenCompose(connector::exec);
    }

    private Flow.Publisher<OutputChunk> chunkSource(CodeSpec spec) {
        CompletableFuture<Flow.Publisher<OutputChunk>> source = binding.call(connector -> {
            if (connector.capabilities().contains(Capability.RUN_CODE)) {
                return CompletableFuture.completedFuture(connector.runCode(spec));
            }
            return ShellFallback.prepareCode(connector, spec, binding.interpreters()).thenCompose(command -> {
                if (connector.capabilities().contains(Capability.EXEC_STREAM)) {
                    return CompletableFuture.completedFuture(connector.execStream(command));
                }
                return connector.exec(command).thenApply(output -> output.timedOut()
                        ? Publishers.fromList(List.of(new OutputChunk(OutputChunk.Kind.ERROR,
                                ResultMapper.timeoutMessage(spec.timeoutSeconds()), null)))
                        : Publishers.fromList(Outputs.splitLines(output)));
            });
        });
        return subscriber -> source.whenComplete((publisher, error) ->
                (error == null ? publisher : Publishers.<OutputChunk>failed(error)).subscribe(subscriber));
    }

    private static ExecuteCodeData codeData(String code, String language, CommandOutput output) {
        return ExecuteCodeData.builder()
                .codeContent(code)
                .language(language)
                .stdout(output == null ? "" : output.stdout())
                .stderr(output == null ? "" : output.stderr())
                .exitCode(exitCodeOf(output))
                .build();
    }

    private static int exitCodeOf(CommandOutput output) {
        if (output == null) {
            return -1;
        }
        return output.timedOut() ? ResultMapper.TIMEOUT_EXIT_CODE : output.exitCode();
    }

    private static final class CodeSink implements ChunkStreams.Sink<ExecuteCodeStreamResult> {
        @Override
        public ExecuteCodeStreamResult output(String text, String type, int chunkIndex) {
            ExecuteCodeStreamResult result = ResultMapper.success(ExecuteCodeStreamResult::new,
                    ExecuteCodeChunkData.builder().text(text).type(type).chunkIndex(chunkIndex).build());
            result.setMessage("Get " + type + " stream successfully");
            return result;
        }

        @Override
        public ExecuteCodeStreamResult finish(int exitCode, int chunkIndex) {
            ExecuteCodeStreamResult result = ResultMapper.success(ExecuteCodeStreamResult::new,
                    ExecuteCodeChunkData.builder().chunkIndex(chunkIndex).exitCode(exitCode).build());
            result.setMessage("Code executed successfully");
            return result;
        }

        @Override
        public ExecuteCodeStreamResult error(String reason, int chunkIndex) {
            return ResultMapper.codeError("execute_code_stream", reason, ExecuteCodeStreamResult.class,
                    ExecuteCodeChunkData.builder().chunkIndex(chunkIndex).exitCode(-1).build());
        }
    }
}
