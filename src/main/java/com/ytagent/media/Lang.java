package com.ytagent.media;

import com.ytagent.Config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Supported content languages and how each one is voiced, captioned and rendered.
 * Voices per language (best first): kokoro (en) -> piper (offline: en, hi, te) -> gemini (free tier, all) -> sapi.
 */
public record Lang(String code, String name, String nativeName, String piperVoice, String font,
                   boolean latin, String bcp47) {

    private static final Map<String, Lang> ALL = new LinkedHashMap<>();

    static {
        add(new Lang("en", "English", "English", "en_US-ryan-high", "Arial", true, "en-US"));
        add(new Lang("hi", "Hindi", "हिन्दी", "hi_IN-pratham-medium", "Nirmala UI", false, "hi-IN"));
        add(new Lang("te", "Telugu", "తెలుగు", "te_IN-venkatesh-medium", "Nirmala UI", false, "te-IN"));
        add(new Lang("pa", "Punjabi", "ਪੰਜਾਬੀ", "", "Nirmala UI", false, "pa-IN"));
        add(new Lang("ta", "Tamil", "தமிழ்", "", "Nirmala UI", false, "ta-IN"));
        add(new Lang("bn", "Bengali", "বাংলা", "", "Nirmala UI", false, "bn-IN"));
        add(new Lang("mr", "Marathi", "मराठी", "", "Nirmala UI", false, "mr-IN"));
        add(new Lang("gu", "Gujarati", "ગુજરાતી", "", "Nirmala UI", false, "gu-IN"));
        add(new Lang("kn", "Kannada", "ಕನ್ನಡ", "", "Nirmala UI", false, "kn-IN"));
        add(new Lang("ml", "Malayalam", "മലയാളം", "", "Nirmala UI", false, "ml-IN"));
        add(new Lang("es", "Spanish", "Español", "", "Arial", true, "es-ES"));
        add(new Lang("fr", "French", "Français", "", "Arial", true, "fr-FR"));
        add(new Lang("de", "German", "Deutsch", "", "Arial", true, "de-DE"));
        add(new Lang("pt", "Portuguese", "Português", "", "Arial", true, "pt-BR"));
        add(new Lang("ar", "Arabic", "العربية", "", "Segoe UI", false, "ar-XA"));
        add(new Lang("ja", "Japanese", "日本語", "", "Yu Gothic UI", false, "ja-JP"));
    }

    private static void add(Lang l) { ALL.put(l.code(), l); }

    public static Lang of(String code) {
        String c = code == null ? "en" : code.strip().toLowerCase(Locale.ROOT);
        Lang l = ALL.get(c);
        if (l == null) throw new IllegalArgumentException("Unsupported language '" + code + "'. Use one of " + ALL.keySet());
        return l;
    }

    public static List<Lang> all() { return new ArrayList<>(ALL.values()); }

    /** Parses "en,hi,te" (duplicates removed, order kept). Empty -> CONTENT_LANGUAGES from .env, default en. */
    public static List<Lang> parse(String csv) {
        String s = csv == null || csv.isBlank() ? Config.get().str("CONTENT_LANGUAGES", "en") : csv;
        List<Lang> out = new ArrayList<>();
        for (String part : s.split("[,\\s]+")) {
            if (part.isBlank()) continue;
            Lang l = of(part);
            if (!out.contains(l)) out.add(l);
        }
        if (out.isEmpty()) out.add(of("en"));
        return out;
    }

    public String label() { return latin ? name : name + " (" + nativeName + ")"; }

    /** Caption font: CAPTION_FONT_<code> overrides, then CAPTION_FONT for Latin languages, else the script's font. */
    public String captionFont() {
        Config c = Config.get();
        String specific = c.str("CAPTION_FONT_" + code.toUpperCase(Locale.ROOT), "");
        if (!specific.isEmpty()) return specific;
        return latin ? c.str("CAPTION_FONT", font) : font;
    }
}
