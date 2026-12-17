package dev.juruc.pixelvoice;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

public final class MainActivity extends Activity {
    static final String EXTRA_SETUP = "dev.juruc.pixelvoice.SETUP";
    private static final String EXTRA_REVIEW = "dev.juruc.pixelvoice.REVIEW";
    private static final int MICROPHONE_PERMISSION_REQUEST = 10;
    private static final int MODEL_FILE_REQUEST = 11;
    private static final int REFINER_FILE_REQUEST = 12;
    private static final String SAVED_TRANSCRIPT = "transcript";
    private static final String SAVED_BEFORE = "beforeRefiner";
    private static final String SAVED_RECORD_AFTER_PERMISSION = "recordAfterPermission";

    private TextView modelStatus;
    private TextView refinerStatus;
    private View refinerActions;
    private ModelStore refinerStore;
    private TextView recordingStatus;
    private TextView setupHint;
    private ProgressBar modelProgress;
    private Button downloadButton;
    private Button importButton;
    private Button cancelModelButton;
    private Button recordButton;
    private Button stopButton;
    private Button cancelButton;
    private Button microphoneButton;
    private EditText transcript;
    private TextView beforeRefiner;
    private VoiceRuntime runtime;
    private VoiceRuntime.Lease lease;
    private VoiceRuntime.Stage stage = VoiceRuntime.Stage.CHECKING_MODEL;
    private boolean pickingModel;
    private boolean recordAfterPermission;

    static Intent setupIntent(Context context) {
        return new Intent(context, MainActivity.class)
                .putExtra(EXTRA_SETUP, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    static Intent reviewIntent(Context context) {
        return new Intent(context, MainActivity.class)
                .putExtra(EXTRA_REVIEW, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        bindViews();
        for (int id : new int[] {R.id.modeRow, R.id.refinerActions, R.id.modelActions}) {
            LinearLayout row = findViewById(id);
            row.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
            int requiredWidth = row.getMeasuredWidth();
            row.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
                int orientation = right - left < requiredWidth ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL;
                if (orientation != row.getOrientation()) row.post(() -> row.setOrientation(orientation));
            });
        }
        transcript.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) { renderCopy(); }
        });
        if (savedInstanceState != null) {
            transcript.setText(savedInstanceState.getCharSequence(SAVED_TRANSCRIPT, ""));
            showBefore(savedInstanceState.getCharSequence(SAVED_BEFORE));
            recordAfterPermission = savedInstanceState.getBoolean(SAVED_RECORD_AFTER_PERMISSION);
        }
        runtime = VoiceApplication.runtimeOf(this);
        applySetup(getIntent());

        Spinner mode = findViewById(R.id.writingMode);
        Switch refiner = findViewById(R.id.refinerEnabled);
        refiner.setChecked(WritingMode.enabled(this));
        EditText vocabulary = findViewById(R.id.vocabulary);
        vocabulary.setText(WritingMode.vocabulary(this));
        vocabulary.setEnabled(refiner.isChecked());
        vocabulary.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) {
                WritingMode.saveVocabulary(MainActivity.this, text.toString());
            }
        });
        mode.setEnabled(refiner.isChecked());
        refiner.setOnCheckedChangeListener((button, enabled) -> {
            WritingMode.setEnabled(this, enabled);
            mode.setEnabled(enabled);
            vocabulary.setEnabled(enabled);
            showAutoHint(mode);
        });
        String setting = WritingMode.setting(this);
        mode.setSelection(WritingMode.AUTO.equals(setting) ? 0 : WritingMode.valueOf(setting).ordinal() + 1);
        mode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                showAutoHint(mode);
                WritingMode.save(MainActivity.this,
                        position == 0 ? WritingMode.AUTO : WritingMode.values()[position - 1].name());
            }

            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        Path files = getFilesDir().toPath();
        refinerStore = new ModelStore(files, new RefinerListener(), this::runOnUiThread, ModelStore.REFINER_ARTIFACT);
        boolean installed = Files.isRegularFile(files.resolve("models").resolve(ModelStore.REFINER_ARTIFACT.fileName()));
        refinerStatus.setText(installed ? R.string.refiner_installed : R.string.refiner_missing);
        refinerActions.setVisibility(installed ? View.GONE : View.VISIBLE);
        findViewById(R.id.downloadRefinerButton).setOnClickListener(
                view -> download(ModelStore.REFINER_URL, refinerStatus));
        findViewById(R.id.importRefinerButton).setOnClickListener(view -> openModelPicker(REFINER_FILE_REQUEST));
        downloadButton.setOnClickListener(view -> download(ModelStore.MODEL_URL, modelStatus));
        importButton.setOnClickListener(view -> openModelPicker(MODEL_FILE_REQUEST));
        cancelModelButton.setOnClickListener(view -> lease().cancelModelSetup());
        recordButton.setOnClickListener(view -> requestRecord());
        stopButton.setOnClickListener(view -> lease().stop());
        cancelButton.setOnClickListener(view -> lease().cancel());
        findViewById(R.id.copyButton).setOnClickListener(view -> copyTranscript());
        findViewById(R.id.reviewDictationButton).setOnClickListener(view -> reviewDictation());
        microphoneButton.setOnClickListener(view -> requestMicrophone(false));
        findViewById(R.id.enableKeyboardButton).setOnClickListener(
                view -> startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)));
        findViewById(R.id.chooseKeyboardButton).setOnClickListener(
                view -> getSystemService(InputMethodManager.class).showInputMethodPicker());
        findViewById(R.id.keyboardSettingsButton).setOnClickListener(view -> openKeyboardSettings());

        lease = runtime.acquire(new RuntimeListener());
    }

    private void showAutoHint(Spinner mode) {
        findViewById(R.id.autoHint).setVisibility(
                mode.isEnabled() && mode.getSelectedItemPosition() == 0 ? View.VISIBLE : View.GONE);
    }

    private void bindViews() {
        modelStatus = findViewById(R.id.modelStatus);
        refinerStatus = findViewById(R.id.refinerStatus);
        refinerActions = findViewById(R.id.refinerActions);
        recordingStatus = findViewById(R.id.recordingStatus);
        setupHint = findViewById(R.id.setupHint);
        modelProgress = findViewById(R.id.modelProgress);
        downloadButton = findViewById(R.id.downloadButton);
        importButton = findViewById(R.id.importButton);
        cancelModelButton = findViewById(R.id.cancelModelButton);
        recordButton = findViewById(R.id.recordButton);
        stopButton = findViewById(R.id.stopButton);
        cancelButton = findViewById(R.id.cancelButton);
        microphoneButton = findViewById(R.id.microphoneButton);
        transcript = findViewById(R.id.transcript);
        beforeRefiner = findViewById(R.id.beforeRefiner);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applySetup(intent);
    }

    private void applySetup(Intent intent) {
        boolean setup = intent.getBooleanExtra(EXTRA_SETUP, false);
        setupHint.setVisibility(setup ? View.VISIBLE : View.GONE);
        if (setup && !microphoneGranted()) {
            microphoneButton.post(() -> microphoneButton.requestRectangleOnScreen(
                    new android.graphics.Rect(0, 0, microphoneButton.getWidth(), microphoneButton.getHeight())));
        }
        if (setup || intent.getBooleanExtra(EXTRA_REVIEW, false)) {
            recordAfterPermission = false;
        }
        if (intent.getBooleanExtra(EXTRA_REVIEW, false)) {
            reviewDictation();
            intent.removeExtra(EXTRA_REVIEW);
        }
    }

    private void showBefore(CharSequence text) {
        beforeRefiner.setText(text);
        beforeRefiner.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    private void reviewDictation() {
        String text = VoiceApplication.of(this).takeReview();
        if (text != null) {
            showBefore(null);
            transcript.setText(text);
            transcript.setSelection(transcript.length());
        }
        renderReview();
    }

    private void renderReview() {
        findViewById(R.id.reviewDictationButton).setVisibility(
                VoiceApplication.of(this).hasReview() ? View.VISIBLE : View.GONE);
    }

    private VoiceRuntime.Lease lease() {
        if (!lease.isActive()) {
            lease = runtime.acquire(new RuntimeListener());
        }
        return lease;
    }

    @Override
    protected void onStart() {
        super.onStart();
        lease();
        renderPermission();
    }

    private void openKeyboardSettings() {
        for (InputMethodInfo method : getSystemService(InputMethodManager.class).getInputMethodList()) {
            if (method.getPackageName().equals(getPackageName())
                    && method.getSettingsActivity() != null) {
                startActivity(new Intent().setClassName(this, method.getSettingsActivity()));
                return;
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        renderReview();
    }

    private boolean microphoneGranted() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRecord() {
        if (microphoneGranted()) {
            lease().start(WritingMode.request(this, null, ""));
            return;
        }
        requestMicrophone(true);
    }

    private void requestMicrophone(boolean recordAfterGrant) {
        recordAfterPermission = recordAfterGrant;
        requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, MICROPHONE_PERMISSION_REQUEST);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != MICROPHONE_PERMISSION_REQUEST) {
            return;
        }
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (granted && recordAfterPermission && stage == VoiceRuntime.Stage.READY) {
            requestRecord();
        } else if (!granted) {
            Toast.makeText(this, R.string.microphone_permission_needed, Toast.LENGTH_LONG).show();
        }
        recordAfterPermission = false;
        renderPermission();
    }

    private void download(String url, TextView status) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException error) {
            status.setText(R.string.model_browser_missing);
        }
    }

    private void openModelPicker(int requestCode) {
        pickingModel = requestCode == MODEL_FILE_REQUEST;
        render();
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/octet-stream");
        startActivityForResult(intent, requestCode);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != MODEL_FILE_REQUEST && requestCode != REFINER_FILE_REQUEST) {
            return;
        }
        pickingModel = false;
        Uri uri = resultCode == RESULT_OK && data != null ? data.getData() : null;
        if (uri == null) {
            render();
            return;
        }
        ModelStore.InputOpener opener = () -> {
            InputStream input = getContentResolver().openInputStream(uri);
            if (input == null) {
                throw new IOException("The selected model file could not be opened");
            }
            return input;
        };
        if (requestCode == REFINER_FILE_REQUEST) {
            refinerActions.setVisibility(View.GONE);
            refinerStatus.setText(getString(R.string.model_importing, 0));
            refinerStore.importModel(opener);
        } else {
            modelStatus.setText(R.string.model_verifying);
            modelProgress.setProgress(0);
            lease().importModel(opener);
        }
    }

    private void renderPermission() {
        microphoneButton.setVisibility(microphoneGranted() ? View.GONE : View.VISIBLE);
    }

    private void render() {
        boolean missing = stage == VoiceRuntime.Stage.MODEL_MISSING && !pickingModel;
        boolean acquiring = stage == VoiceRuntime.Stage.ACQUIRING_MODEL;
        boolean recording = stage == VoiceRuntime.Stage.RECORDING;
        boolean finishing = stage == VoiceRuntime.Stage.FINISHING;
        boolean idle = stage == VoiceRuntime.Stage.READY || stage == VoiceRuntime.Stage.RELEASED;

        downloadButton.setVisibility(missing ? View.VISIBLE : View.GONE);
        importButton.setVisibility(missing ? View.VISIBLE : View.GONE);
        importButton.setEnabled(missing);
        cancelModelButton.setVisibility(acquiring ? View.VISIBLE : View.GONE);
        modelProgress.setVisibility(
                stage == VoiceRuntime.Stage.CHECKING_MODEL || acquiring ? View.VISIBLE : View.GONE);

        boolean active = recording || finishing;
        recordButton.setVisibility(active ? View.GONE : View.VISIBLE);
        recordButton.setEnabled(idle);
        stopButton.setVisibility(active ? View.VISIBLE : View.GONE);
        stopButton.setEnabled(recording);
        cancelButton.setVisibility(active ? View.VISIBLE : View.GONE);
        cancelButton.setEnabled(active);
        renderCopy();
        transcript.setEnabled(idle || stage == VoiceRuntime.Stage.ERROR);
        findViewById(R.id.reviewDictationButton).setEnabled(idle || stage == VoiceRuntime.Stage.ERROR);
        getWindow().getDecorView().setKeepScreenOn(recording || finishing);

        int label = switch (stage) {
            case CHECKING_MODEL, MODEL_MISSING, ACQUIRING_MODEL -> R.string.state_model_required;
            case LOADING -> R.string.state_loading;
            case READY -> R.string.state_ready;
            case RECORDING -> R.string.state_recording;
            case FINISHING -> R.string.state_finishing;
            case CANCELLING -> R.string.state_cancelling;
            case ERROR -> R.string.state_error;
            case RELEASED -> R.string.state_released;
        };
        recordingStatus.setText(label);
    }

    private void renderCopy() {
        boolean available = transcript.length() > 0 && stage != VoiceRuntime.Stage.RECORDING
                && stage != VoiceRuntime.Stage.FINISHING;
        findViewById(R.id.copyButton).setVisibility(available ? View.VISIBLE : View.GONE);
    }

    private void copyTranscript() {
        ClipboardManager clipboard = getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.transcript_hint), transcript.getText()));
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putCharSequence(SAVED_TRANSCRIPT, transcript.getText());
        if (beforeRefiner.getVisibility() == View.VISIBLE) {
            outState.putCharSequence(SAVED_BEFORE, beforeRefiner.getText());
        }
        outState.putBoolean(SAVED_RECORD_AFTER_PERMISSION, recordAfterPermission);
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onStop() {
        recordAfterPermission = false;
        if (lease.isActive()) {
            lease.stop();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        refinerStore.close();
        lease.close();
        super.onDestroy();
    }

    private final class RefinerListener implements ModelStore.Listener {
        @Override public void onChecking() { }
        @Override public void onMissing() { }
        @Override public void onCancelled() { }

        @Override
        public void onProgress(long bytes, long totalBytes) {
            refinerStatus.setText(getString(R.string.model_importing, (int) (bytes * 100 / totalBytes)));
        }

        @Override
        public void onReady(Path modelPath) {
            refinerStatus.setText(R.string.refiner_installed);
        }

        @Override
        public void onError(String message) {
            refinerStatus.setText(getString(R.string.model_error, message));
            refinerActions.setVisibility(View.VISIBLE);
        }
    }

    private final class RuntimeListener implements VoiceRuntime.Listener {
        @Override
        public void onStage(VoiceRuntime.Stage next) {
            stage = next;
            if (next == VoiceRuntime.Stage.RECORDING) showBefore(null);
            switch (next) {
                case CHECKING_MODEL -> {
                    modelStatus.setText(R.string.model_verifying);
                    modelProgress.setProgress(0);
                }
                case MODEL_MISSING -> modelStatus.setText(R.string.model_missing);
                case LOADING, READY, RECORDING, FINISHING, CANCELLING, ERROR ->
                        modelStatus.setText(R.string.model_ready);
                case ACQUIRING_MODEL, RELEASED -> { }
            }
            render();
        }

        @Override
        public void onModelProgress(long bytes, long totalBytes) {
            int percent = (int) (bytes * 100 / totalBytes);
            modelProgress.setProgress(percent);
            modelStatus.setText(getString(R.string.model_importing, percent));
        }

        @Override
        public void onRefined(String raw, String text) {
            showBefore(raw.equals(text) ? null : getString(R.string.before_refiner, raw));
        }

        @Override
        public void onTranscript(String text, boolean isFinal) {
            transcript.setText(text);
            transcript.setSelection(transcript.length());
            if (isFinal) {
                transcript.setEnabled(true);
            }
        }

        @Override
        public void onError(String message) {
            switch (stage) {
                case CHECKING_MODEL, MODEL_MISSING, ACQUIRING_MODEL ->
                        modelStatus.setText(getString(R.string.model_error, message));
                default -> recordingStatus.setText(getString(R.string.recording_error, message));
            }
        }
    }
}
