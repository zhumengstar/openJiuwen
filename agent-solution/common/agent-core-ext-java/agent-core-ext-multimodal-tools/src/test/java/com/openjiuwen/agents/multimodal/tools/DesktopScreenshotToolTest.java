/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ObservationTestImages;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.ToolOutputs;
import com.openjiuwen.agents.multimodal.desktop.DesktopConnector;
import com.openjiuwen.agents.multimodal.desktop.DesktopEnvironmentException;
import com.openjiuwen.agents.multimodal.desktop.DesktopScreenshotResult;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Contract tests of {@code desktop_screenshot} against a fake connector.
 *
 * @since 0.1.3
 */
class DesktopScreenshotToolTest {
    private final ObservationToolServices services = ObservationToolServices.createDefault();

    /**
     * Fake connector producing a fixed capture and tracking concurrency.
     */
    private static final class FakeConnector implements DesktopConnector {
        private final boolean isFailing;
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicInteger maxInFlight = new AtomicInteger();

        private FakeConnector(boolean isFailing) {
            this.isFailing = isFailing;
        }

        @Override
        public DesktopScreenshotResult screenshot(String connectionId, int screenId)
                throws DesktopEnvironmentException {
            int active = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(active, Math::max);
            try {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
            } finally {
                inFlight.decrementAndGet();
            }
            if (isFailing) {
                throw new DesktopEnvironmentException(MaterialReasons.ENVIRONMENT_UNAVAILABLE, "没有桌面会话");
            }
            byte[] png = ObservationTestImages.png(ObservationTestImages.quadrantImage(4, 3));
            return new DesktopScreenshotResult(connectionId, "test-machine", screenId, 4, 3, Instant.now(), png);
        }

        @Override
        public String describeBackend() {
            return "fake";
        }
    }

    /**
     * Cast the tool output data payload to a map.
     *
     * @param output tool output to project
     * @return the data payload as a string keyed map
     */
    private static Map<String, Object> dataOf(ToolOutput output) {
        return ToolOutputs.asMap(output.getData());
    }

    @Test
    void successPayloadCarriesProvenance() throws Exception {
        DesktopScreenshotTool tool = new DesktopScreenshotTool(services, new FakeConnector(false));
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of()));
        assertThat(output.isSuccess()).isTrue();
        assertThat(dataOf(output).get("connectionId")).isEqualTo("local");
        assertThat(dataOf(output).get("machineId")).isEqualTo("test-machine");
        assertThat(dataOf(output).get("backend")).isEqualTo("fake");
        OffsetDateTime.parse(String.valueOf(dataOf(output).get("capturedAt")));
        Map<String, Object> screen = ToolOutputs.asMap(dataOf(output).get("screen"));
        assertThat(screen.get("width")).isEqualTo(4);
        assertThat(screen.get("height")).isEqualTo(3);
        assertThat(dataOf(output).get("asset")).isNotNull();
    }

    @Test
    void captureIsStoredAsAssetAndChainable() throws Exception {
        DesktopScreenshotTool tool = new DesktopScreenshotTool(services, new FakeConnector(false));
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of()));
        Map<String, Object> asset = ToolOutputs.asMap(dataOf(output).get("asset"));
        String assetId = String.valueOf(asset.get("assetId"));
        assertThat(services.store().getOriginal(assetId)).isNotNull();

        ImageCropTool crop = new ImageCropTool(services);
        ToolOutput cropped = ToolOutputs.output(crop.invoke(
                Map.of("source", "asset:" + assetId, "region", Map.of("x", 0, "y", 0, "width", 2, "height", 2))));
        assertThat(cropped.isSuccess()).isTrue();
    }

    @Test
    void backendFailureSurfacesReason() throws Exception {
        DesktopScreenshotTool tool = new DesktopScreenshotTool(services, new FakeConnector(true));
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of()));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).startsWith(MaterialReasons.ENVIRONMENT_UNAVAILABLE);
        assertThat(dataOf(output).get("stage")).isEqualTo("capture");
    }

    @Test
    void negativeScreenIdFails() throws Exception {
        DesktopScreenshotTool tool = new DesktopScreenshotTool(services, new FakeConnector(false));
        ToolOutput output = ToolOutputs.output(tool.invoke(Map.of("screenId", -1)));
        assertThat(output.isSuccess()).isFalse();
        assertThat(output.getError()).contains(MaterialReasons.CONTENT_INVALID);
    }

    @Test
    void sameConnectionRunsSerially() throws Exception {
        FakeConnector connector = new FakeConnector(false);
        DesktopScreenshotTool tool = new DesktopScreenshotTool(services, connector);
        ExecutorService pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            Future<Object> first = pool.submit(() -> tool.invoke(Map.of("connectionId", "conn-1")));
            Future<Object> second = pool.submit(() -> tool.invoke(Map.of("connectionId", "conn-1")));
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
            assertThat(ToolOutputs.output(first.get()).isSuccess()).isTrue();
            assertThat(ToolOutputs.output(second.get()).isSuccess()).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(connector.maxInFlight.get()).isEqualTo(1);
    }
}
