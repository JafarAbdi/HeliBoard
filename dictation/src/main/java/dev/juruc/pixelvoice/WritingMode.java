package dev.juruc.pixelvoice;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

record RefineRequest(WritingMode mode, List<String> vocabulary, String beforeCursor) {
    static RefineRequest resolve(WritingMode mode, String words, String beforeCursor) {
        if (mode == WritingMode.OFF) return new RefineRequest(mode, List.of(), "");
        List<String> terms = Arrays.stream(words.split("[,\\r\\n]"))
                .map(String::strip).filter(term -> !term.isEmpty()).distinct()
                .collect(Collectors.toUnmodifiableList());
        return new RefineRequest(mode, terms, beforeCursor);
    }
}

enum WritingMode {
    MINIMAL, CASUAL, FORMAL, PROMPT,
    // why: raw dictation needs a distinct mode because null means no pending recording.
    OFF;

    static final String AUTO = "AUTO";
    private static final String ENABLED = "refiner_enabled";
    private static final String KEY = "writing_mode";
    private static final String VOCABULARY = "refiner_vocabulary";

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences("dictation", Context.MODE_PRIVATE);
    }

    static String setting(Context context) {
        return preferences(context).getString(KEY, AUTO);
    }

    static void save(Context context, String setting) {
        preferences(context).edit().putString(KEY, setting).apply();
    }

    static boolean enabled(Context context) {
        return preferences(context).getBoolean(ENABLED, true);
    }

    static void setEnabled(Context context, boolean enabled) {
        preferences(context).edit().putBoolean(ENABLED, enabled).apply();
    }

    static String vocabulary(Context context) {
        return preferences(context).getString(VOCABULARY, "");
    }

    static void saveVocabulary(Context context, String words) {
        preferences(context).edit().putString(VOCABULARY, words).apply();
    }

    static RefineRequest request(Context context, String packageName, String beforeCursor) {
        WritingMode mode = resolve(enabled(context), setting(context), packageName);
        return RefineRequest.resolve(mode, vocabulary(context), beforeCursor);
    }

    static WritingMode resolve(boolean enabled, String setting, String packageName) {
        if (!enabled) return OFF;
        return AUTO.equals(setting) ? forPackage(packageName) : valueOf(setting);
    }

    static WritingMode forPackage(String packageName) {
        if (packageName == null) return MINIMAL;
        String pkg = packageName.trim().toLowerCase(Locale.ROOT);
        if (PROMPT_PACKAGES.contains(pkg)) return PROMPT;
        if (FORMAL_PACKAGES.contains(pkg)) return FORMAL;
        if (CASUAL_PACKAGES.contains(pkg)) return CASUAL;
        return MINIMAL;
    }

    private static final Set<String> CASUAL_PACKAGES = Set.of(
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.slack",
            "com.discord",
            "org.telegram.messenger",
            "org.thoughtcrime.securesms",
            "com.facebook.orca",
            "com.microsoft.teams",
            "com.instagram.android",
            "com.beeper.android",
            "jp.naver.line.android");

    private static final Set<String> FORMAL_PACKAGES = Set.of(
            "com.google.android.gm",
            "com.microsoft.office.outlook",
            "com.readdle.spark",
            "ch.protonmail.android",
            "com.superhuman.mail",
            "com.yahoo.mobile.client.android.mail");

    private static final Set<String> PROMPT_PACKAGES = Set.of(
            "com.openai.chatgpt",
            "com.anthropic.claude",
            "ai.perplexity.app.android",
            "com.google.android.apps.bard",
            "com.microsoft.copilot",
            "com.termux");
}
