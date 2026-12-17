package dev.juruc.pixelvoice;

import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

record Transcript(String raw, String text) {}

final class RecordingController implements AutoCloseable {
    enum State {
        LOADING,
        READY,
        RECORDING,
        FINISHING,
        CANCELLING,
        ERROR
    }

    interface Engine extends AutoCloseable {
        void load(String modelPath);

        void start(RefineRequest request);

        String feed(short[] pcm);

        Transcript finish();

        void cancel();

        void reset();

        @Override
        void close();
    }

    interface AudioSource extends AutoCloseable {
        void start();

        int read(short[] destination);

        void stop();

        @Override
        void close();
    }

    interface AudioSourceFactory {
        AudioSource create();

        int blockSamples();
    }

    interface Listener {
        void onState(long generation, State state);

        void onTranscript(long generation, String text, boolean isFinal);

        default void onRefined(long generation, Transcript result) {}

        void onError(long generation, String message);

        default void onTiming(long generation, Timing timing) {}
    }

    // Durations are monotonic nanoseconds. -1 means no audio or nonblank transcript was delivered.
    record Timing(long blocks, long firstCaptureNanos, long queueTotalNanos, long queueMaxNanos,
            long feedTotalNanos, long feedMaxNanos, long finalizeNanos,
            long firstUiTranscriptNanos, long uiCallbacks, long uiQueueTotalNanos,
            long uiQueueMaxNanos) {}

    private enum Terminal {
        FINISH,
        CANCEL
    }

    private sealed interface CaptureMessage permits AudioBlock, CaptureEnded {}

    private record AudioBlock(short[] samples, long deliveredNanos, long queuedNanos)
            implements CaptureMessage {}

    private record CaptureEnded(Throwable failure) implements CaptureMessage {}

    private record CaptureClosure(long generation, CompletionStage<Void> completion) {}

    private static final class Session {
        final long generation;
        final CompletableFuture<Void> modelLoad;
        final BlockingQueue<CaptureMessage> queue = new LinkedBlockingQueue<>();
        final AtomicBoolean captureRequested = new AtomicBoolean(true);
        final AtomicBoolean stopSignalled = new AtomicBoolean();
        final AtomicReference<Terminal> terminal = new AtomicReference<>(Terminal.FINISH);
        final AtomicReference<Throwable> endingFailure = new AtomicReference<>();
        final AtomicReference<CaptureEnded> captureResult = new AtomicReference<>();
        final CountDownLatch stopComplete = new CountDownLatch(1);
        final CountDownLatch captureClosed = new CountDownLatch(1);
        final CompletableFuture<Void> captureClosure = new CompletableFuture<>();
        volatile AudioSource source;
        final long startedNanos;
        // Inference owns these aggregates; the final UI callback reads them after publication.
        long blocks;
        long firstCaptureNanos = -1;
        long queueTotalNanos;
        long queueMaxNanos;
        long feedTotalNanos;
        long feedMaxNanos;
        long finalizeNanos;
        // Only UI callbacks write these fields.
        long firstUiTranscriptNanos = -1;
        long uiCallbacks;
        long uiQueueTotalNanos;
        long uiQueueMaxNanos;

        Session(long generation, long startedNanos, CompletableFuture<Void> modelLoad) {
            this.generation = generation;
            this.modelLoad = modelLoad;
            this.startedNanos = startedNanos;
        }

        Timing timing() {
            return new Timing(blocks, firstCaptureNanos, queueTotalNanos, queueMaxNanos,
                    feedTotalNanos, feedMaxNanos, finalizeNanos, firstUiTranscriptNanos,
                    uiCallbacks, uiQueueTotalNanos, uiQueueMaxNanos);
        }

        void requestCancel() {
            terminal.set(Terminal.CANCEL);
            captureRequested.set(false);
        }
    }

    private final Engine engine;
    private final AudioSourceFactory audioFactory;
    private final Listener listener;
    private final Executor uiExecutor;
    private final ExecutorService inferenceExecutor;
    private final LongSupplier nanoTime;
    private State state = State.LOADING;
    private long generation;
    private Session session;
    private CompletableFuture<Void> modelLoad;
    private CaptureClosure captureClosure;
    private boolean closed;

    RecordingController(
            Engine engine,
            AudioSourceFactory audioFactory,
            Listener listener,
            Executor uiExecutor) {
        this(engine, audioFactory, listener, uiExecutor, Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "pixel-voice-inference");
            thread.setDaemon(true);
            return thread;
        }));
    }

    RecordingController(
            Engine engine,
            AudioSourceFactory audioFactory,
            Listener listener,
            Executor uiExecutor,
            ExecutorService inferenceExecutor) {
        this(engine, audioFactory, listener, uiExecutor, inferenceExecutor, System::nanoTime);
    }

    RecordingController(
            Engine engine,
            AudioSourceFactory audioFactory,
            Listener listener,
            Executor uiExecutor,
            ExecutorService inferenceExecutor,
            LongSupplier nanoTime) {
        this.nanoTime = Objects.requireNonNull(nanoTime);
        this.engine = Objects.requireNonNull(engine);
        this.audioFactory = Objects.requireNonNull(audioFactory);
        this.listener = Objects.requireNonNull(listener);
        this.uiExecutor = Objects.requireNonNull(uiExecutor);
        this.inferenceExecutor = Objects.requireNonNull(inferenceExecutor);
    }

    synchronized State state() {
        return state;
    }

    synchronized long loadModel(String modelPath) {
        requireOpen();
        if (state == State.RECORDING || state == State.FINISHING || state == State.CANCELLING) {
            throw new IllegalStateException("Cannot load a model during recording");
        }
        long loadGeneration = ++generation;
        CompletableFuture<Void> outcome = new CompletableFuture<>();
        inferenceExecutor.execute(() -> {
            try {
                engine.load(modelPath);
                outcome.complete(null);
                synchronized (RecordingController.this) {
                    if (generation != loadGeneration || closed) {
                        return;
                    }
                    setStateLocked(State.READY, loadGeneration);
                }
            } catch (Throwable error) {
                outcome.completeExceptionally(error);
                fail(loadGeneration, error);
            }
        });
        modelLoad = outcome;
        setStateLocked(State.LOADING, loadGeneration);
        return loadGeneration;
    }

    synchronized long startRecording(RefineRequest request) {
        requireOpen();
        if (state != State.READY && (state != State.LOADING || modelLoad == null)) {
            throw new IllegalStateException("Recorder is not ready");
        }
        Session next = new Session(++generation, nanoTime.getAsLong(), modelLoad);
        session = next;
        captureClosure = new CaptureClosure(next.generation, next.captureClosure);
        setStateLocked(State.RECORDING, next.generation);

        inferenceExecutor.execute(() -> runInference(next, request));
        Thread captureThread = new Thread(() -> runCapture(next), "pixel-voice-capture");
        captureThread.setDaemon(true);
        captureThread.start();
        return next.generation;
    }

    synchronized CompletionStage<Void> captureClosure(long expectedGeneration) {
        if (captureClosure == null || captureClosure.generation != expectedGeneration) {
            throw new IllegalArgumentException("No capture for generation " + expectedGeneration);
        }
        return captureClosure.completion;
    }

    void stop() {
        Session current;
        synchronized (this) {
            if (state != State.RECORDING) {
                return;
            }
            current = session;
            current.terminal.set(Terminal.FINISH);
            current.captureRequested.set(false);
            setStateLocked(State.FINISHING, current.generation);
        }
        stopSource(current);
    }

    void cancel() {
        Session current;
        synchronized (this) {
            if (state != State.RECORDING && state != State.FINISHING) {
                return;
            }
            current = session;
            current.requestCancel();
            setStateLocked(State.CANCELLING, current.generation);
        }
        cancelEngine(current);
        stopSource(current);
    }

    private void runCapture(Session current) {
        AudioSource source = null;
        Throwable failure = null;
        try {
            source = audioFactory.create();
            current.source = source;
            if (current.captureRequested.get()) {
                source.start();
            }
            int blockSamples = audioFactory.blockSamples();
            if (blockSamples <= 0) {
                throw new IllegalStateException("Audio block size is invalid");
            }
            while (current.captureRequested.get()) {
                short[] buffer = new short[blockSamples];
                int count = source.read(buffer);
                long deliveredNanos = nanoTime.getAsLong();
                boolean captureRequested = current.captureRequested.get();
                if (count < 0) {
                    if (captureRequested) {
                        throw new IllegalStateException("Microphone read failed with code " + count);
                    }
                    break;
                }
                if (count == 0) {
                    if (!captureRequested) {
                        break;
                    }
                    continue;
                }
                if (!captureRequested && current.terminal.get() == Terminal.CANCEL) {
                    break;
                }
                short[] owned = count == buffer.length ? buffer : java.util.Arrays.copyOf(buffer, count);
                current.queue.put(new AudioBlock(owned, deliveredNanos, nanoTime.getAsLong()));
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            if (current.captureRequested.get()) {
                failure = new IllegalStateException("Microphone capture was interrupted", error);
            }
        } catch (Throwable error) {
            if (current.captureRequested.get()) {
                failure = error;
            }
        } finally {
            try {
                failure = closeSource(source, failure);
                current.source = null;
                if (!current.captureRequested.get()) {
                    failure = awaitStopRequest(current, failure);
                }
                failure = combineFailures(failure, current.endingFailure.get());
                CaptureEnded ended = new CaptureEnded(failure);
                current.captureResult.set(ended);
                current.captureClosed.countDown();
                current.queue.offer(ended);
            } finally {
                current.captureClosure.complete(null);
            }
        }
    }

    private void runInference(Session current, RefineRequest request) {
        try {
            current.modelLoad.join();
        } catch (CompletionException error) {
            current.requestCancel();
            stopSource(current);
            current.captureClosure.join();
            fail(current.generation, combineFailures(
                    error.getCause(), current.captureResult.get().failure()));
            return;
        }
        boolean cancellableCallInProgress = false;
        try {
            if (current.terminal.get() == Terminal.CANCEL) {
                completeCancellation(current);
                return;
            }
            engine.start(request);
            while (true) {
                CaptureMessage message = current.queue.take();
                if (message instanceof AudioBlock block) {
                    if (current.terminal.get() != Terminal.CANCEL) {
                        long dequeuedNanos = nanoTime.getAsLong();
                        long queueNanos = dequeuedNanos - block.queuedNanos();
                        if (current.blocks++ == 0) {
                            current.firstCaptureNanos = block.deliveredNanos() - current.startedNanos;
                        }
                        current.queueTotalNanos += queueNanos;
                        current.queueMaxNanos = Math.max(current.queueMaxNanos, queueNanos);
                        cancellableCallInProgress = true;
                        long feedStartedNanos = nanoTime.getAsLong();
                        String preview = engine.feed(block.samples());
                        long feedNanos = nanoTime.getAsLong() - feedStartedNanos;
                        current.feedTotalNanos += feedNanos;
                        current.feedMaxNanos = Math.max(current.feedMaxNanos, feedNanos);
                        cancellableCallInProgress = false;
                        if (current.terminal.get() != Terminal.CANCEL) {
                            postTranscript(current, new Transcript(preview, preview), false);
                        }
                    }
                    continue;
                }
                CaptureEnded ended = (CaptureEnded) message;
                if (ended.failure() != null) {
                    cancelEngine(current);
                    recover(current, combineFailures(ended.failure(), current.endingFailure.get()));
                } else if (current.terminal.get() == Terminal.CANCEL) {
                    completeCancellation(current);
                } else {
                    cancellableCallInProgress = true;
                    long finalizeStartedNanos = nanoTime.getAsLong();
                    Transcript result = engine.finish();
                    current.finalizeNanos = nanoTime.getAsLong() - finalizeStartedNanos;
                    cancellableCallInProgress = false;
                    if (current.terminal.get() == Terminal.CANCEL) {
                        completeCancellation(current);
                    } else {
                        postTranscript(current, result, true);
                        complete(current);
                    }
                }
                return;
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            abortAndRecover(current, error);
        } catch (RuntimeException error) {
            if (cancellableCallInProgress && current.terminal.get() == Terminal.CANCEL) {
                completeCancellation(current);
            } else {
                abortAndRecover(current, error);
            }
        } catch (Error error) {
            abortAndRecover(current, error);
            throw error;
        }
    }

    private void completeCancellation(Session current) {
        CaptureEnded ended;
        try {
            ended = awaitCaptureEnd(current);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            recover(current, combineFailures(error, current.endingFailure.get()));
            return;
        }
        Throwable failure = combineFailures(ended.failure(), current.endingFailure.get());
        if (failure != null) {
            recover(current, failure);
            return;
        }
        try {
            engine.reset();
        } catch (RuntimeException error) {
            fail(current.generation, error);
            return;
        }
        complete(current);
    }

    private void abortAndRecover(Session current, Throwable failure) {
        current.requestCancel();
        cancelEngine(current);
        stopSource(current);
        try {
            CaptureEnded ended = awaitCaptureEnd(current);
            recover(current, combineFailures(failure, ended.failure()));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            recover(current, combineFailures(failure, error));
        }
    }

    private static CaptureEnded awaitCaptureEnd(Session current) throws InterruptedException {
        current.captureClosed.await();
        return current.captureResult.get();
    }

    private void recover(Session failed, Throwable error) {
        try {
            engine.reset();
        } catch (Throwable resetError) {
            fail(failed.generation, combineFailures(error, resetError));
            return;
        }
        synchronized (this) {
            if (session != failed || generation != failed.generation || closed) {
                return;
            }
            session = null;
            state = State.READY;
            String message = messageOf(error);
            post(failed.generation, () -> {
                listener.onState(failed.generation, State.READY);
                listener.onError(failed.generation, message);
            });
        }
    }

    private void complete(Session completed) {
        synchronized (this) {
            if (session != completed || generation != completed.generation || closed) {
                return;
            }
            session = null;
            setStateLocked(State.READY, completed.generation);
        }
    }

    private void fail(long expectedGeneration, Throwable error) {
        Session failedSession;
        synchronized (this) {
            if (generation != expectedGeneration || closed) {
                return;
            }
            failedSession = session;
            session = null;
            state = State.ERROR;
            if (failedSession != null) {
                failedSession.requestCancel();
            }
        }
        if (failedSession != null) {
            stopSource(failedSession);
        }
        post(expectedGeneration, () -> {
            listener.onState(expectedGeneration, State.ERROR);
            listener.onError(expectedGeneration, messageOf(error));
        });
    }

    private void setStateLocked(State next, long expectedGeneration) {
        state = next;
        post(expectedGeneration, () -> listener.onState(expectedGeneration, next));
    }

    private void postTranscript(Session current, Transcript result, boolean isFinal) {
        long postedNanos = nanoTime.getAsLong();
        post(current.generation, () -> {
            long deliveredNanos = nanoTime.getAsLong();
            long uiQueueNanos = deliveredNanos - postedNanos;
            current.uiCallbacks++;
            current.uiQueueTotalNanos += uiQueueNanos;
            current.uiQueueMaxNanos = Math.max(current.uiQueueMaxNanos, uiQueueNanos);
            if (current.firstUiTranscriptNanos == -1 && !result.text().isBlank()) {
                current.firstUiTranscriptNanos = deliveredNanos - current.startedNanos;
            }
            if (isFinal) {
                listener.onTiming(current.generation, current.timing());
                listener.onRefined(current.generation, result);
            }
            listener.onTranscript(current.generation, result.text(), isFinal);
        });
    }

    private void post(long expectedGeneration, Runnable callback) {
        uiExecutor.execute(() -> {
            synchronized (RecordingController.this) {
                if (closed || generation != expectedGeneration) {
                    return;
                }
            }
            callback.run();
        });
    }

    private static String messageOf(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private void cancelEngine(Session current) {
        try {
            engine.cancel();
        } catch (RuntimeException error) {
            current.endingFailure.compareAndSet(null, error);
        }
    }

    private static void stopSource(Session current) {
        if (!current.stopSignalled.compareAndSet(false, true)) {
            return;
        }
        try {
            AudioSource source = current.source;
            if (source != null) {
                source.stop();
            }
        } catch (RuntimeException error) {
            current.endingFailure.compareAndSet(null, error);
        } finally {
            current.stopComplete.countDown();
        }
    }

    private static Throwable closeSource(AudioSource source, Throwable failure) {
        if (source == null) {
            return failure;
        }
        try {
            source.close();
        } catch (RuntimeException error) {
            return combineFailures(failure, error);
        }
        return failure;
    }

    private static Throwable awaitStopRequest(Session current, Throwable failure) {
        try {
            current.stopComplete.await();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            return combineFailures(failure, error);
        }
        return failure;
    }

    private static Throwable combineFailures(Throwable first, Throwable second) {
        if (first == null) {
            return second;
        }
        if (second != null && second != first) {
            first.addSuppressed(second);
        }
        return first;
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Recorder is closed");
        }
    }

    @Override
    public void close() {
        Session current;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            ++generation;
            current = session;
            if (current != null) {
                current.requestCancel();
            }
        }
        if (current != null) {
            cancelEngine(current);
            stopSource(current);
        }
        inferenceExecutor.execute(() -> {
            try {
                engine.reset();
            } finally {
                engine.close();
            }
        });
        inferenceExecutor.shutdown();
    }
}
