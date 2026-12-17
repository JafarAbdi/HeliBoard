package dev.juruc.pixelvoice;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

public final class RecordingControllerTest {
    private static final RefineRequest MINIMAL_REQUEST = new RefineRequest(WritingMode.MINIMAL, List.of(), "");

    private RecordingController controller;

    @After
    public void closeController() {
        if (controller != null) {
            controller.close();
        }
    }

    @Test
    public void initialLoadingWithoutAnEnqueuedModelCannotCapture() {
        FakeAudioFactory audio = new FakeAudioFactory(new short[][] {{1}});
        controller = new RecordingController(new FakeEngine(), audio, new ListenerAdapter(), Runnable::run);

        assertThrows(IllegalStateException.class, () -> controller.startRecording(MINIMAL_REQUEST));
        assertFalse(audio.sourceAlive);
    }

    @Test
    public void captureCanStartOnceLoadIsEnqueuedBeforeExecutorRunsIt() throws Exception {
        CountDownLatch allowExecutor = new CountDownLatch(1);
        ExecutorService inference = Executors.newSingleThreadExecutor();
        inference.execute(() -> await(allowExecutor));
        FakeEngine engine = new FakeEngine();
        FakeAudioFactory audio = new FakeAudioFactory(new short[][] {{1, 2}, {3}});
        AtomicReference<String> finalText = new AtomicReference<>();
        controller = new RecordingController(engine, audio, new ListenerAdapter() {
            @Override
            public void onTranscript(long generation, String text, boolean isFinal) {
                if (isFinal) finalText.set(text);
            }
        }, Runnable::run, inference);
        try {
            controller.loadModel("model.gguf");
            controller.startRecording(MINIMAL_REQUEST);
            assertTrue(audio.allBlocksRead.await(5, TimeUnit.SECONDS));
            assertEquals(0, engine.loadCount.get());
            assertTrue(engine.blocks.isEmpty());
            controller.stop();
            assertTrue(audio.closed.await(5, TimeUnit.SECONDS));
        } finally {
            allowExecutor.countDown();
        }
        inference.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals("final:3", finalText.get());
        assertEquals(RecordingController.State.READY, controller.state());
    }

    @Test
    public void stopDuringLoadClosesCaptureAndDrainsEveryBlockAfterLoadSucceeds() throws Exception {
        GatedLoadEngine engine = new GatedLoadEngine();
        FakeAudioFactory audio = new FakeAudioFactory(new short[][] {{1, 2}, {3}, {4, 5, 6}});
        AtomicReference<String> finalText = new AtomicReference<>();
        ExecutorService inference = Executors.newSingleThreadExecutor();
        controller = new RecordingController(engine, audio, new ListenerAdapter() {
            @Override
            public void onTranscript(long generation, String text, boolean isFinal) {
                if (isFinal) finalText.set(text);
            }
        }, Runnable::run, inference);
        try {
            controller.loadModel("model.gguf");
            await(engine.loadEntered);
            long generation = controller.startRecording(MINIMAL_REQUEST);
            await(audio.allBlocksRead);
            assertEquals(0, engine.starts.get());
            assertTrue(engine.blocks.isEmpty());
            controller.stop();
            controller.captureClosure(generation).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertFalse(audio.sourceAlive);
            assertEquals(RecordingController.State.FINISHING, controller.state());
            assertNull(finalText.get());
        } finally {
            engine.allowLoad.countDown();
        }
        inference.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(1, engine.starts.get());
        assertEquals("final:6", finalText.get());
        assertEquals(3, engine.blocks.size());
        assertArrayEquals(new short[] {1, 2}, engine.blocks.get(0));
        assertArrayEquals(new short[] {3}, engine.blocks.get(1));
        assertArrayEquals(new short[] {4, 5, 6}, engine.blocks.get(2));
        assertEquals(RecordingController.State.READY, controller.state());
    }

    @Test
    public void cancelDuringLoadClosesCaptureWithoutStartingNativeAndCanRestart() throws Exception {
        GatedLoadEngine engine = new GatedLoadEngine();
        FakeAudioFactory audio = new FakeAudioFactory(new short[][] {{1}});
        List<String> transcripts = new ArrayList<>();
        ExecutorService inference = Executors.newSingleThreadExecutor();
        controller = new RecordingController(engine, audio, new ListenerAdapter() {
            @Override
            public void onTranscript(long generation, String text, boolean isFinal) {
                transcripts.add(text);
            }
        }, Runnable::run, inference);
        try {
            controller.loadModel("model.gguf");
            await(engine.loadEntered);
            long generation = controller.startRecording(MINIMAL_REQUEST);
            await(audio.allBlocksRead);
            controller.cancel();
            controller.captureClosure(generation).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertFalse(audio.sourceAlive);
            assertEquals(RecordingController.State.CANCELLING, controller.state());
            assertEquals(0, engine.starts.get());
        } finally {
            engine.allowLoad.countDown();
        }
        inference.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(0, engine.starts.get());
        assertTrue(engine.blocks.isEmpty());
        assertTrue(transcripts.isEmpty());
        assertEquals(RecordingController.State.READY, controller.state());

        controller.startRecording(MINIMAL_REQUEST);
        controller.stop();
        inference.submit(() -> {}).get(5, TimeUnit.SECONDS);
        assertEquals(1, engine.loadCount.get());
        assertEquals(1, engine.starts.get());
        assertEquals(RecordingController.State.READY, controller.state());
    }

    @Test
    public void closeDuringLoadWaitsForCaptureBeforeNativeTeardownAndDropsCallbacks() throws Exception {
        BlockingCloseAudioFactory audio = new BlockingCloseAudioFactory();
        GatedLoadEngine engine = new GatedLoadEngine();
        AtomicInteger callbacks = new AtomicInteger();
        BlockingQueue<Runnable> ui = new LinkedBlockingQueue<>();
        ExecutorService inference = Executors.newSingleThreadExecutor();
        controller = new RecordingController(engine, audio, new ListenerAdapter() {
            @Override
            public void onState(long generation, RecordingController.State state) {
                callbacks.incrementAndGet();
            }

            @Override
            public void onTranscript(long generation, String text, boolean isFinal) {
                callbacks.incrementAndGet();
            }
        }, ui::add, inference);
        try {
            controller.loadModel("model.gguf");
            await(engine.loadEntered);
            long generation = controller.startRecording(MINIMAL_REQUEST);
            await(audio.readEntered);
            controller.close();
            await(audio.closeEntered);
            assertFalse(controller.captureClosure(generation).toCompletableFuture().isDone());
            engine.allowLoad.countDown();
            await(engine.loaded);
            assertEquals(0, engine.resetCount.get());
            assertEquals(1, engine.closed.getCount());
            audio.allowClose.countDown();
            await(engine.closed);
            assertTrue(audio.closed);
            assertEquals(0, engine.starts.get());
            assertTrue(engine.blocks.isEmpty());
            Runnable callback;
            while ((callback = ui.poll()) != null) callback.run();
            assertEquals(0, callbacks.get());
        } finally {
            engine.allowLoad.countDown();
            audio.allowClose.countDown();
        }
    }

    @Test
    public void failedOverlappingLoadReportsOriginalFailureForRecordingNotReady() throws Exception {
        assertOverlappingLoadFailure(false);
    }

    @Test
    public void failedOverlappingLoadKeepsOriginalFailureAndCombinesShutdownFailures() throws Exception {
        assertOverlappingLoadFailure(true);
    }

    private void assertOverlappingLoadFailure(boolean failShutdown) throws Exception {
        GatedLoadEngine engine = new GatedLoadEngine();
        IllegalStateException failure = new IllegalStateException("model load failed");
        engine.loadFailure = failure;
        FailingShutdownAudioFactory failingAudio = new FailingShutdownAudioFactory();
        FakeAudioFactory audio = new FakeAudioFactory(new short[][] {{1}});
        AtomicReference<String> error = new AtomicReference<>();
        AtomicLong errorGeneration = new AtomicLong();
        List<RecordingController.State> states = new ArrayList<>();
        ExecutorService inference = Executors.newSingleThreadExecutor();
        controller = new RecordingController(engine, failShutdown ? failingAudio : audio,
                new ListenerAdapter() {
                    @Override
                    public void onState(long generation, RecordingController.State state) {
                        states.add(state);
                    }

                    @Override
                    public void onError(long generation, String message) {
                        errorGeneration.set(generation);
                        error.set(message);
                    }
                }, Runnable::run, inference);
        long generation;
        try {
            controller.loadModel("model.gguf");
            await(engine.loadEntered);
            generation = controller.startRecording(MINIMAL_REQUEST);
            await(failShutdown ? failingAudio.readEntered : audio.allBlocksRead);
        } finally {
            engine.allowLoad.countDown();
        }
        inference.submit(() -> {}).get(5, TimeUnit.SECONDS);
        controller.captureClosure(generation).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertEquals(generation, errorGeneration.get());
        assertEquals("model load failed", error.get());
        assertEquals(List.of(RecordingController.State.LOADING, RecordingController.State.RECORDING,
                RecordingController.State.ERROR), states);
        assertEquals(RecordingController.State.ERROR, controller.state());
        assertEquals(0, engine.starts.get());
        assertEquals(0, engine.resetCount.get());
        assertTrue(engine.blocks.isEmpty());
        if (failShutdown) {
            assertTrue(failingAudio.stopAttempted);
            assertTrue(failingAudio.closeAttempted);
            assertEquals("close failed", failure.getSuppressed()[0].getMessage());
            assertEquals("stop failed", failure.getSuppressed()[0].getSuppressed()[0].getMessage());
        } else {
            assertFalse(audio.sourceAlive);
        }
    }

    @Test
    public void timingSeparatesCaptureQueueNativeAndUiDelivery() throws Exception {
        assertTiming("preview", 200);
    }

    @Test
    public void emptyPreviewDoesNotCountAsFirstUiTranscript() throws Exception {
        assertTiming("", 260);
    }

    private void assertTiming(String previewText, long firstUiTranscriptNanos) throws Exception {
        AtomicLong clock = new AtomicLong();
        CountDownLatch captureQueued = new CountDownLatch(1);
        CountDownLatch allowInference = new CountDownLatch(1);
        CountDownLatch stopped = new CountDownLatch(1);
        BlockingQueue<Runnable> ui = new LinkedBlockingQueue<>();
        AtomicReference<RecordingController.Timing> timing = new AtomicReference<>();
        AtomicInteger transcripts = new AtomicInteger();
        FakeEngine engine = new FakeEngine() {
            @Override
            public void start(RefineRequest request) {
                await(captureQueued);
                await(allowInference);
            }

            @Override
            public String feed(short[] pcm) {
                clock.addAndGet(30);
                return previewText;
            }

            @Override
            public Transcript finish() {
                clock.addAndGet(40);
                return new Transcript("final", "final");
            }
        };
        RecordingController.AudioSourceFactory audio = new RecordingController.AudioSourceFactory() {
            @Override
            public RecordingController.AudioSource create() {
                return new RecordingController.AudioSource() {
                    boolean delivered;

                    @Override
                    public void start() {}

                    @Override
                    public int read(short[] destination) {
                        if (!delivered) {
                            delivered = true;
                            clock.set(20);
                            return 1;
                        }
                        captureQueued.countDown();
                        await(stopped);
                        return 0;
                    }

                    @Override
                    public void stop() {
                        stopped.countDown();
                    }

                    @Override
                    public void close() {}
                };
            }

            @Override
            public int blockSamples() {
                return 1;
            }
        };
        ExecutorService inference = Executors.newSingleThreadExecutor();
        controller = new RecordingController(engine, audio, new ListenerAdapter() {
            @Override
            public void onTranscript(long generation, String text, boolean isFinal) {
                transcripts.incrementAndGet();
                if (isFinal) assertNotNull(timing.get());
            }

            @Override
            public void onTiming(long generation, RecordingController.Timing result) {
                assertNull(timing.get());
                timing.set(result);
            }
        }, ui::add, inference, clock::get);
        controller.loadModel("model.gguf");
        inference.submit(() -> {}).get(5, TimeUnit.SECONDS);
        ui.clear();
        controller.startRecording(MINIMAL_REQUEST);
        ui.remove().run();
        assertTrue(captureQueued.await(5, TimeUnit.SECONDS));
        clock.set(50);
        allowInference.countDown();
        Runnable preview = ui.poll(5, TimeUnit.SECONDS);
        assertNotNull(preview);
        clock.set(100);
        controller.stop();
        inference.submit(() -> {}).get(5, TimeUnit.SECONDS);

        clock.set(200);
        preview.run();
        assertNull(timing.get());
        clock.set(260);
        Runnable callback;
        while ((callback = ui.poll()) != null) callback.run();

        assertEquals(2, transcripts.get());
        assertEquals(new RecordingController.Timing(
                1, 20, 30, 30, 30, 30, 40, firstUiTranscriptNanos, 2, 240, 120), timing.get());
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    @Test
    public void stopDrainsEveryCapturedBlockBeforeFinalizing() throws Exception {
        FakeEngine engine = new FakeEngine();
        FakeAudioFactory audio = new FakeAudioFactory(new short[][] {{1, 2}, {3}, {4, 5, 6}});
        AtomicReference<String> finalText = new AtomicReference<>();
        CountDownLatch ready = new CountDownLatch(1);
        List<Transcript> refined = new ArrayList<>();
        CountDownLatch readyAfterStop = new CountDownLatch(2);
        CountDownLatch finished = new CountDownLatch(1);
        ExecutorService inference = Executors.newSingleThreadExecutor();
        controller = new RecordingController(
                engine,
                audio,
                new ListenerAdapter() {
                    @Override
                    public void onState(long generation, RecordingController.State state) {
                        if (state == RecordingController.State.READY) {
                            ready.countDown();
                            readyAfterStop.countDown();
                        }
                    }

                    @Override
                    public void onRefined(long generation, Transcript result) {
                        refined.add(result);
                    }

                    @Override
                    public void onTranscript(long generation, String text, boolean isFinal) {
                        if (isFinal) {
                            finalText.set(text);
                            finished.countDown();
                        }
                    }
                },
                Runnable::run,
                inference);

        controller.loadModel("model.gguf");
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        controller.startRecording(MINIMAL_REQUEST);
        assertTrue(audio.allBlocksRead.await(5, TimeUnit.SECONDS));
        controller.stop();
        assertTrue(finished.await(5, TimeUnit.SECONDS));
        assertTrue(readyAfterStop.await(5, TimeUnit.SECONDS));
        assertEquals(List.of(new Transcript("raw:6", "final:6")), refined);

        assertEquals("final:6", finalText.get());
        assertEquals(3, engine.blocks.size());
        assertArrayEquals(new short[] {1, 2}, engine.blocks.get(0));
        assertArrayEquals(new short[] {3}, engine.blocks.get(1));
        assertArrayEquals(new short[] {4, 5, 6}, engine.blocks.get(2));
        assertEquals(RecordingController.State.READY, controller.state());
    }

    @Test
    public void cancelDoesNotReturnReadyUntilMicrophoneIsClosed() throws Exception {
        FakeEngine engine = new FakeEngine();
        BlockingCloseAudioFactory audio = new BlockingCloseAudioFactory();
        CountDownLatch initialReady = new CountDownLatch(1);
        CountDownLatch readyBeforeClose = new CountDownLatch(1);
        CountDownLatch readyAfterClose = new CountDownLatch(1);
        AtomicInteger readyCount = new AtomicInteger();
        ExecutorService inference = Executors.newSingleThreadExecutor();
        controller = new RecordingController(
                engine,
                audio,
                new ListenerAdapter() {
                    @Override
                    public void onState(long generation, RecordingController.State state) {
                        if (state != RecordingController.State.READY) {
                            return;
                        }
                        if (readyCount.incrementAndGet() == 1) {
                            initialReady.countDown();
                        } else if (audio.closed) {
                            readyAfterClose.countDown();
                        } else {
                            readyBeforeClose.countDown();
                        }
                    }
                },
                Runnable::run,
                inference);

        controller.loadModel("model.gguf");
        assertTrue(initialReady.await(5, TimeUnit.SECONDS));
        controller.startRecording(MINIMAL_REQUEST);
        assertTrue(audio.readEntered.await(5, TimeUnit.SECONDS));
        controller.cancel();
        assertTrue(audio.closeEntered.await(5, TimeUnit.SECONDS));

        assertFalse("READY published while the microphone was still open",
                readyBeforeClose.await(1, TimeUnit.SECONDS));
        audio.allowClose.countDown();
        assertTrue(readyAfterClose.await(5, TimeUnit.SECONDS));
    }

    @Test
    public void cancelDuringSourceInitializationWaitsForSourceClose() throws Exception {
        FakeEngine engine = new FakeEngine();
        DelayedAudioFactory audio = new DelayedAudioFactory();
        CountDownLatch initialReady = new CountDownLatch(1);
        CountDownLatch recoveredReady = new CountDownLatch(1);
        AtomicInteger readyCount = new AtomicInteger();
        controller = new RecordingController(
                engine,
                audio,
                new ListenerAdapter() {
                    @Override
                    public void onState(long generation, RecordingController.State state) {
                        if (state == RecordingController.State.READY) {
                            if (readyCount.incrementAndGet() == 1) {
                                initialReady.countDown();
                            } else {
                                recoveredReady.countDown();
                            }
                        }
                    }
                },
                Runnable::run);

        controller.loadModel("model.gguf");
        assertTrue(initialReady.await(5, TimeUnit.SECONDS));
        controller.startRecording(MINIMAL_REQUEST);
        assertTrue(audio.createEntered.await(5, TimeUnit.SECONDS));
        controller.cancel();
        assertEquals(RecordingController.State.CANCELLING, controller.state());

        audio.allowCreate.countDown();
        assertTrue(audio.closed.await(5, TimeUnit.SECONDS));
        assertTrue(recoveredReady.await(5, TimeUnit.SECONDS));
        assertFalse(audio.started);
    }

    @Test
    public void stopAndCloseFailuresRecoverOnlyAfterCloseWasAttempted() throws Exception {
        FakeEngine engine = new FakeEngine();
        FailingShutdownAudioFactory audio = new FailingShutdownAudioFactory();
        CountDownLatch initialReady = new CountDownLatch(1);
        CountDownLatch recoveredReady = new CountDownLatch(1);
        CountDownLatch errorReported = new CountDownLatch(1);
        AtomicInteger readyCount = new AtomicInteger();
        AtomicReference<String> errorMessage = new AtomicReference<>();
        controller = new RecordingController(
                engine,
                audio,
                new ListenerAdapter() {
                    @Override
                    public void onState(long generation, RecordingController.State state) {
                        if (state == RecordingController.State.READY) {
                            if (readyCount.incrementAndGet() == 1) {
                                initialReady.countDown();
                            } else {
                                recoveredReady.countDown();
                            }
                        }
                    }

                    @Override
                    public void onError(long generation, String message) {
                        errorMessage.set(message);
                        errorReported.countDown();
                    }
                },
                Runnable::run);

        controller.loadModel("model.gguf");
        assertTrue(initialReady.await(5, TimeUnit.SECONDS));
        controller.startRecording(MINIMAL_REQUEST);
        assertTrue(audio.readEntered.await(5, TimeUnit.SECONDS));
        controller.stop();
        assertTrue(errorReported.await(5, TimeUnit.SECONDS));

        assertTrue(audio.stopAttempted);
        assertTrue(audio.closeAttempted);
        assertTrue(recoveredReady.await(5, TimeUnit.SECONDS));
        assertEquals("close failed", errorMessage.get());
        assertEquals(RecordingController.State.READY, controller.state());
    }

    @Test
    public void captureFailureCanRetryWithoutReloadingModel() throws Exception {
        FakeEngine engine = new FakeEngine();
        RetryAudioFactory audio = new RetryAudioFactory();
        CountDownLatch firstReady = new CountDownLatch(1);
        CountDownLatch recoveredReady = new CountDownLatch(1);
        CountDownLatch retryReady = new CountDownLatch(1);
        CountDownLatch errorReported = new CountDownLatch(1);
        AtomicInteger readyCount = new AtomicInteger();
        AtomicReference<String> errorMessage = new AtomicReference<>();
        controller = new RecordingController(
                engine,
                audio,
                new ListenerAdapter() {
                    @Override
                    public void onState(long generation, RecordingController.State state) {
                        if (state != RecordingController.State.READY) {
                            return;
                        }
                        switch (readyCount.incrementAndGet()) {
                            case 1 -> firstReady.countDown();
                            case 2 -> recoveredReady.countDown();
                            case 3 -> retryReady.countDown();
                            default -> { }
                        }
                    }

                    @Override
                    public void onError(long generation, String message) {
                        errorMessage.set(message);
                        errorReported.countDown();
                    }
                },
                Runnable::run);

        controller.loadModel("model.gguf");
        assertTrue(firstReady.await(5, TimeUnit.SECONDS));
        controller.startRecording(MINIMAL_REQUEST);
        assertTrue(errorReported.await(5, TimeUnit.SECONDS));
        assertTrue(recoveredReady.await(5, TimeUnit.SECONDS));
        assertEquals("Microphone read failed with code -7", errorMessage.get());

        controller.startRecording(MINIMAL_REQUEST);
        assertTrue(audio.retryReadEntered.await(5, TimeUnit.SECONDS));
        controller.stop();
        assertTrue(retryReady.await(5, TimeUnit.SECONDS));
        assertEquals(1, engine.loadCount.get());
        assertTrue(engine.resetCount.get() >= 1);
        assertEquals(RecordingController.State.READY, controller.state());
    }

    @Test
    public void closeWaitsForMicrophoneCloseBeforeEngineClose() throws Exception {
        BlockingCloseAudioFactory audio = new BlockingCloseAudioFactory();
        CloseTrackingEngine engine = new CloseTrackingEngine(audio);
        CountDownLatch ready = new CountDownLatch(1);
        controller = new RecordingController(
                engine,
                audio,
                new ListenerAdapter() {
                    @Override
                    public void onState(long generation, RecordingController.State state) {
                        if (state == RecordingController.State.READY) {
                            ready.countDown();
                        }
                    }
                },
                Runnable::run);

        controller.loadModel("model.gguf");
        assertTrue(ready.await(5, TimeUnit.SECONDS));
        controller.startRecording(MINIMAL_REQUEST);
        assertTrue(audio.readEntered.await(5, TimeUnit.SECONDS));
        controller.close();
        controller = null;
        assertTrue(audio.closeEntered.await(5, TimeUnit.SECONDS));
        assertFalse(engine.closedBeforeMicrophone);

        audio.allowClose.countDown();
        assertTrue(engine.closed.await(5, TimeUnit.SECONDS));
        assertFalse(engine.closedBeforeMicrophone);
    }

    @Test
    public void cancelKeepsExistingVisibleTextAndReturnsReady() throws Exception {
        BlockingEngine engine = new BlockingEngine();
        FakeAudioFactory audio = new FakeAudioFactory(new short[][] {{7, 8}});
        AtomicReference<String> visibleText = new AtomicReference<>("Keep this text");
        AtomicReference<String> errorMessage = new AtomicReference<>();
        CountDownLatch firstReady = new CountDownLatch(1);
        CountDownLatch secondReady = new CountDownLatch(1);
        AtomicInteger readyCount = new AtomicInteger();
        ExecutorService inference = Executors.newSingleThreadExecutor();
        controller = new RecordingController(
                engine,
                audio,
                new ListenerAdapter() {
                    @Override
                    public void onState(long generation, RecordingController.State state) {
                        if (state == RecordingController.State.READY) {
                            if (readyCount.incrementAndGet() == 1) {
                                firstReady.countDown();
                            } else {
                                secondReady.countDown();
                            }
                        }
                    }

                    @Override
                    public void onTranscript(long generation, String text, boolean isFinal) {
                        visibleText.set(text);
                    }

                    @Override
                    public void onError(long generation, String message) {
                        errorMessage.set(message);
                    }
                },
                Runnable::run,
                inference);

        controller.loadModel("model.gguf");
        assertTrue(firstReady.await(5, TimeUnit.SECONDS));
        controller.startRecording(MINIMAL_REQUEST);
        assertTrue(engine.feedEntered.await(5, TimeUnit.SECONDS));
        controller.cancel();
        assertTrue(secondReady.await(5, TimeUnit.SECONDS));
        inference.submit(() -> {}).get(5, TimeUnit.SECONDS);

        assertNull(errorMessage.get());
        assertEquals("Keep this text", visibleText.get());
        assertEquals(RecordingController.State.READY, controller.state());
        assertTrue(engine.cancelled);
    }

    @Test
    public void cancelDuringFinishKeepsPreviewWithoutReportingAbort() throws Exception {
        FinishBlockingEngine engine = new FinishBlockingEngine();
        FakeAudioFactory audio = new FakeAudioFactory(new short[][] {{9}});
        AtomicReference<String> visibleText = new AtomicReference<>("Previous text");
        AtomicReference<String> errorMessage = new AtomicReference<>();
        CountDownLatch firstReady = new CountDownLatch(1);
        CountDownLatch secondReady = new CountDownLatch(1);
        CountDownLatch preview = new CountDownLatch(1);
        AtomicInteger readyCount = new AtomicInteger();
        ExecutorService inference = Executors.newSingleThreadExecutor();
        controller = new RecordingController(
                engine,
                audio,
                new ListenerAdapter() {
                    @Override
                    public void onState(long generation, RecordingController.State state) {
                        if (state == RecordingController.State.READY) {
                            if (readyCount.incrementAndGet() == 1) {
                                firstReady.countDown();
                            } else {
                                secondReady.countDown();
                            }
                        }
                    }

                    @Override
                    public void onTranscript(long generation, String text, boolean isFinal) {
                        visibleText.set(text);
                        if (!isFinal) {
                            preview.countDown();
                        }
                    }

                    @Override
                    public void onError(long generation, String message) {
                        errorMessage.set(message);
                    }
                },
                Runnable::run,
                inference);

        controller.loadModel("model.gguf");
        assertTrue(firstReady.await(5, TimeUnit.SECONDS));
        controller.startRecording(MINIMAL_REQUEST);
        assertTrue(preview.await(5, TimeUnit.SECONDS));
        controller.stop();
        assertTrue(engine.finishEntered.await(5, TimeUnit.SECONDS));
        controller.cancel();
        assertTrue(secondReady.await(5, TimeUnit.SECONDS));
        inference.submit(() -> {}).get(5, TimeUnit.SECONDS);

        assertNull(errorMessage.get());
        assertEquals("preview", visibleText.get());
        assertEquals(RecordingController.State.READY, controller.state());
        assertEquals(1, engine.resetCount.get());
        assertFalse(audio.sourceAlive);
    }

    @Test
    public void cancelAfterCaptureClosedOverridesQueuedFinish() throws Exception {
        BacklogBlockingEngine engine = new BacklogBlockingEngine();
        FakeAudioFactory audio = new FakeAudioFactory(new short[][] {{1}, {2}});
        AtomicReference<String> visibleText = new AtomicReference<>("Previous text");
        AtomicReference<String> errorMessage = new AtomicReference<>();
        CountDownLatch firstReady = new CountDownLatch(1);
        CountDownLatch secondReady = new CountDownLatch(1);
        CountDownLatch preview = new CountDownLatch(1);
        AtomicInteger readyCount = new AtomicInteger();
        ExecutorService inference = Executors.newSingleThreadExecutor();
        controller = new RecordingController(
                engine,
                audio,
                new ListenerAdapter() {
                    @Override
                    public void onState(long generation, RecordingController.State state) {
                        if (state == RecordingController.State.READY) {
                            if (readyCount.incrementAndGet() == 1) {
                                firstReady.countDown();
                            } else {
                                secondReady.countDown();
                            }
                        }
                    }

                    @Override
                    public void onTranscript(long generation, String text, boolean isFinal) {
                        visibleText.set(text);
                        if (!isFinal) {
                            preview.countDown();
                        }
                    }

                    @Override
                    public void onError(long generation, String message) {
                        errorMessage.set(message);
                    }
                },
                Runnable::run,
                inference);

        controller.loadModel("model.gguf");
        assertTrue(firstReady.await(5, TimeUnit.SECONDS));
        controller.startRecording(MINIMAL_REQUEST);
        assertTrue(preview.await(5, TimeUnit.SECONDS));
        assertTrue(engine.backlogFeedEntered.await(5, TimeUnit.SECONDS));
        controller.stop();
        assertTrue(audio.closed.await(5, TimeUnit.SECONDS));
        controller.cancel();
        assertTrue(secondReady.await(5, TimeUnit.SECONDS));
        inference.submit(() -> {}).get(5, TimeUnit.SECONDS);

        assertNull(errorMessage.get());
        assertEquals("preview", visibleText.get());
        assertEquals(0, engine.finishCount.get());
        assertEquals(1, engine.resetCount.get());
        assertEquals(RecordingController.State.READY, controller.state());
        assertFalse(audio.sourceAlive);
    }

    private static class ListenerAdapter implements RecordingController.Listener {
        @Override
        public void onState(long generation, RecordingController.State state) {}

        @Override
        public void onTranscript(long generation, String text, boolean isFinal) {}

        @Override
        public void onError(long generation, String message) {
            throw new AssertionError(message);
        }
    }

    static class FakeEngine implements RecordingController.Engine {
        final List<short[]> blocks = new ArrayList<>();
        final CountDownLatch loaded = new CountDownLatch(1);
        final AtomicInteger loadCount = new AtomicInteger();
        final AtomicInteger resetCount = new AtomicInteger();
        volatile boolean cancelled;

        @Override
        public void load(String modelPath) {
            loadCount.incrementAndGet();
            loaded.countDown();
        }

        @Override
        public void start(RefineRequest request) {}

        @Override
        public String feed(short[] pcm) {
            blocks.add(pcm.clone());
            return "preview";
        }

        @Override
        public Transcript finish() {
            int samples = blocks.stream().mapToInt(block -> block.length).sum();
            return new Transcript("raw:" + samples, "final:" + samples);
        }

        @Override
        public void cancel() {
            cancelled = true;
        }

        @Override
        public void reset() {
            resetCount.incrementAndGet();
        }

        @Override
        public void close() {}
    }

    private static final class GatedLoadEngine extends FakeEngine {
        final CountDownLatch loadEntered = new CountDownLatch(1);
        final CountDownLatch allowLoad = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final AtomicInteger starts = new AtomicInteger();
        RuntimeException loadFailure;

        @Override
        public void load(String modelPath) {
            loadEntered.countDown();
            await(allowLoad);
            super.load(modelPath);
            if (loadFailure != null) throw loadFailure;
        }

        @Override
        public void start(RefineRequest request) {
            starts.incrementAndGet();
        }

        @Override
        public void close() {
            closed.countDown();
        }
    }

    private static final class CloseTrackingEngine extends FakeEngine {
        final BlockingCloseAudioFactory audio;
        final CountDownLatch closed = new CountDownLatch(1);
        volatile boolean closedBeforeMicrophone;

        CloseTrackingEngine(BlockingCloseAudioFactory audio) {
            this.audio = audio;
        }

        @Override
        public void reset() {
            closedBeforeMicrophone |= !audio.closed;
            super.reset();
        }

        @Override
        public void close() {
            closedBeforeMicrophone |= !audio.closed;
            closed.countDown();
        }
    }

    private static final class BlockingEngine extends FakeEngine {
        final CountDownLatch feedEntered = new CountDownLatch(1);
        final CountDownLatch cancelSignal = new CountDownLatch(1);

        @Override
        public String feed(short[] pcm) {
            feedEntered.countDown();
            try {
                cancelSignal.await();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("aborted");
        }

        @Override
        public void cancel() {
            super.cancel();
            cancelSignal.countDown();
        }
    }

    private static final class FinishBlockingEngine extends FakeEngine {
        final CountDownLatch finishEntered = new CountDownLatch(1);
        final CountDownLatch cancelSignal = new CountDownLatch(1);

        @Override
        public Transcript finish() {
            finishEntered.countDown();
            try {
                cancelSignal.await();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("aborted");
        }

        @Override
        public void cancel() {
            super.cancel();
            cancelSignal.countDown();
        }
    }

    private static final class BacklogBlockingEngine extends FakeEngine {
        final CountDownLatch backlogFeedEntered = new CountDownLatch(1);
        final CountDownLatch cancelSignal = new CountDownLatch(1);
        final AtomicInteger feedCount = new AtomicInteger();
        final AtomicInteger finishCount = new AtomicInteger();

        @Override
        public String feed(short[] pcm) {
            if (feedCount.incrementAndGet() == 1) {
                return super.feed(pcm);
            }
            backlogFeedEntered.countDown();
            try {
                cancelSignal.await();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("aborted");
        }

        @Override
        public Transcript finish() {
            finishCount.incrementAndGet();
            return new Transcript("unexpected final", "unexpected final");
        }

        @Override
        public void cancel() {
            super.cancel();
            cancelSignal.countDown();
        }
    }

    private static final class DelayedAudioFactory
            implements RecordingController.AudioSourceFactory {
        final CountDownLatch createEntered = new CountDownLatch(1);
        final CountDownLatch allowCreate = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        volatile boolean started;

        @Override
        public RecordingController.AudioSource create() {
            createEntered.countDown();
            try {
                allowCreate.await();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
            return new RecordingController.AudioSource() {
                @Override
                public void start() {
                    started = true;
                }

                @Override
                public int read(short[] destination) {
                    return 0;
                }

                @Override
                public void stop() {}

                @Override
                public void close() {
                    closed.countDown();
                }
            };
        }

        @Override
        public int blockSamples() {
            return 8;
        }
    }

    private static final class FailingShutdownAudioFactory
            implements RecordingController.AudioSourceFactory {
        final CountDownLatch readEntered = new CountDownLatch(1);
        final CountDownLatch stopped = new CountDownLatch(1);
        volatile boolean stopAttempted;
        volatile boolean closeAttempted;

        @Override
        public RecordingController.AudioSource create() {
            return new RecordingController.AudioSource() {
                @Override
                public void start() {}

                @Override
                public int read(short[] destination) {
                    readEntered.countDown();
                    try {
                        stopped.await();
                        return 0;
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                }

                @Override
                public void stop() {
                    stopAttempted = true;
                    stopped.countDown();
                    throw new IllegalStateException("stop failed");
                }

                @Override
                public void close() {
                    closeAttempted = true;
                    throw new IllegalStateException("close failed");
                }
            };
        }

        @Override
        public int blockSamples() {
            return 8;
        }
    }

    private static final class RetryAudioFactory
            implements RecordingController.AudioSourceFactory {
        final AtomicInteger sources = new AtomicInteger();
        final CountDownLatch retryReadEntered = new CountDownLatch(1);
        final CountDownLatch retryStopped = new CountDownLatch(1);

        @Override
        public RecordingController.AudioSource create() {
            boolean fail = sources.getAndIncrement() == 0;
            return new RecordingController.AudioSource() {
                @Override
                public void start() {}

                @Override
                public int read(short[] destination) {
                    if (fail) {
                        return -7;
                    }
                    retryReadEntered.countDown();
                    try {
                        retryStopped.await();
                        return 0;
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                }

                @Override
                public void stop() {
                    retryStopped.countDown();
                }

                @Override
                public void close() {
                    retryStopped.countDown();
                }
            };
        }

        @Override
        public int blockSamples() {
            return 8;
        }
    }

    private static final class BlockingCloseAudioFactory
            implements RecordingController.AudioSourceFactory {
        final CountDownLatch readEntered = new CountDownLatch(1);
        final CountDownLatch closeEntered = new CountDownLatch(1);
        final CountDownLatch allowClose = new CountDownLatch(1);
        final CountDownLatch stopped = new CountDownLatch(1);
        volatile boolean closed;

        @Override
        public RecordingController.AudioSource create() {
            return new RecordingController.AudioSource() {
                @Override
                public void start() {}

                @Override
                public int read(short[] destination) {
                    readEntered.countDown();
                    try {
                        stopped.await();
                        return 0;
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                }

                @Override
                public void stop() {
                    stopped.countDown();
                }

                @Override
                public void close() {
                    closeEntered.countDown();
                    try {
                        allowClose.await();
                        closed = true;
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    }
                }
            };
        }

        @Override
        public int blockSamples() {
            return 8;
        }
    }

    static final class FakeAudioFactory implements RecordingController.AudioSourceFactory {
        final CountDownLatch allBlocksRead = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        private final short[][] blocks;
        volatile boolean sourceAlive;

        FakeAudioFactory(short[][] blocks) {
            this.blocks = blocks;
        }

        @Override
        public RecordingController.AudioSource create() {
            sourceAlive = true;
            return new RecordingController.AudioSource() {
                private final CountDownLatch stopped = new CountDownLatch(1);
                private int index;

                @Override
                public void start() {}

                @Override
                public int read(short[] destination) {
                    if (index < blocks.length) {
                        short[] block = blocks[index++];
                        System.arraycopy(block, 0, destination, 0, block.length);
                        if (index == blocks.length) {
                            allBlocksRead.countDown();
                        }
                        return block.length;
                    }
                    try {
                        stopped.await();
                        return 0;
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        return -1;
                    }
                }

                @Override
                public void stop() {
                    stopped.countDown();
                }

                @Override
                public void close() {
                    sourceAlive = false;
                    closed.countDown();
                    stopped.countDown();
                }
            };
        }

        @Override
        public int blockSamples() {
            return 8;
        }
    }
}
