package io.github.matand299.livetranscribe;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Live transcription: Google's speech engine on the phone (free, no limit),
 * restarted right after every phrase so listening is near-continuous,
 * with system sounds muted while listening. Text accumulates until reset.
 * Translation to Hebrew goes through the Claude API with the user's key.
 */
public class MainActivity extends Activity implements RecognitionListener {

    static final String[][] LANGS = {
            {"ro-RO", "רומנית"}, {"en-US", "אנגלית"}, {"ru-RU", "רוסית"}, {"ar-IL", "ערבית"},
            {"fr-FR", "צרפתית"}, {"de-DE", "גרמנית"}, {"es-ES", "ספרדית"}, {"it-IT", "איטלקית"},
            {"hu-HU", "הונגרית"}, {"uk-UA", "אוקראינית"}, {"pl-PL", "פולנית"}, {"bg-BG", "בולגרית"},
            {"tr-TR", "טורקית"}, {"pt-PT", "פורטוגזית"}, {"he-IL", "עברית (תמלול בלבד)"}
    };
    static final long PARA_GAP_MS = 3000;   // a longer silence starts a new paragraph
    static final int BG = 0xFF121416, PANEL = 0xFF1A1D20, TEXT = 0xFFE9E7E3, MUTED = 0xFF8B9095,
            ACCENT = 0xFF3F9A9C, DANGER = 0xFFC25B55, LINE = 0x33FFFFFF;
    static final String DEFAULT_MODEL = "claude-haiku-5-5";
    static final String SYSTEM_PROMPT = "You translate live speech transcripts into natural, fluent Hebrew. "
            + "The input comes from automatic speech recognition and may contain recognition errors or missing "
            + "punctuation; infer the intended meaning. Reply with the Hebrew translation only: no notes, no quotes, "
            + "no original text.";
    // Streams that carry the recognizer's start/stop beeps on most phones
    static final int[] MUTE_STREAMS = {AudioManager.STREAM_MUSIC, AudioManager.STREAM_SYSTEM, AudioManager.STREAM_NOTIFICATION};

    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService net = Executors.newSingleThreadExecutor();   // one thread keeps translations in order
    SharedPreferences prefs;
    AudioManager audio;
    SpeechRecognizer recognizer;
    boolean running = false, muted = false, resetArmed = false, langReady = false;
    int clientErrors = 0;

    ScrollView scroll;
    LinearLayout inner, log;
    TextView live, status, emptyHint;
    Button startBtn, resetBtn, jumpBtn;
    Spinner langSpinner;

    static class Block {
        TextView orig, tr;
        final StringBuilder origText = new StringBuilder();
        final ArrayList<String> parts = new ArrayList<>();
    }

    final List<Block> blocks = new ArrayList<>();
    Block cur;
    long lastFinalAt = 0, lastFinalTime = 0;
    String lastPartial = "", lastFinal = "";
    final ArrayList<String> history = new ArrayList<>();

    final Runnable listenRunnable = this::listen;
    final Runnable disarmReset = () -> {
        resetArmed = false;
        resetBtn.setText("איפוס");
        resetBtn.setBackground(bg(Color.TRANSPARENT, LINE));
    };

    /* ---------------- helpers ---------------- */

    int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    int fontSp() { return prefs.getInt("fs", 22); }
    String mode() { return prefs.getString("mode", "both"); }
    boolean translateOn() { return prefs.getBoolean("translate", true); }
    String apiKey() { return prefs.getString("apikey", "").trim(); }

    String model() {
        String m = prefs.getString("model", DEFAULT_MODEL).trim();
        return m.isEmpty() ? DEFAULT_MODEL : m;
    }

    String lang() {
        int p = langSpinner.getSelectedItemPosition();
        return LANGS[p < 0 ? 0 : p][0];
    }

    boolean needsTranslation() { return translateOn() && !lang().startsWith("he"); }

    GradientDrawable bg(int color, int stroke) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(10));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    Button button(String text, int fill) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTextColor(fill == 0 ? TEXT : Color.WHITE);
        b.setBackground(bg(fill == 0 ? Color.TRANSPARENT : fill, fill == 0 ? LINE : 0));
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setMinHeight(dp(48));
        b.setMinimumHeight(dp(48));
        b.setStateListAnimator(null);
        return b;
    }

    LinearLayout.LayoutParams lp(int w, float weight, int marginStart) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        p.setMarginStart(marginStart);
        return p;
    }

    void setStatus(String s) { status.setText(s); }

    /* ---------------- UI ---------------- */

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("live_transcribe", MODE_PRIVATE);
        audio = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        getWindow().setStatusBarColor(PANEL);
        getWindow().setNavigationBarColor(BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        // top bar
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(PANEL);
        bar.setPadding(dp(10), dp(10), dp(10), dp(8));

        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER_VERTICAL);
        startBtn = button("▶ התחל", ACCENT);
        row1.addView(startBtn, lp(0, 1f, 0));

        langSpinner = new Spinner(this);
        String[] names = new String[LANGS.length];
        for (int i = 0; i < LANGS.length; i++) names[i] = LANGS[i][1];
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, names) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView v = (TextView) super.getView(position, convertView, parent);
                v.setTextColor(TEXT);
                v.setTextSize(16);
                return v;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        langSpinner.setAdapter(adapter);
        langSpinner.setBackground(bg(Color.TRANSPARENT, LINE));
        langSpinner.setMinimumHeight(dp(48));
        langSpinner.setPadding(dp(10), 0, dp(10), 0);
        row1.addView(langSpinner, lp(0, 1f, dp(8)));

        resetBtn = button("איפוס", 0);
        row1.addView(resetBtn, lp(ViewGroup.LayoutParams.WRAP_CONTENT, 0f, dp(8)));
        bar.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER_VERTICAL);
        row2.setPadding(0, dp(8), 0, 0);
        Button copyBtn = button("העתק הכל", 0);
        Button settingsBtn = button("⚙ הגדרות", 0);
        row2.addView(copyBtn, lp(ViewGroup.LayoutParams.WRAP_CONTENT, 0f, 0));
        row2.addView(settingsBtn, lp(ViewGroup.LayoutParams.WRAP_CONTENT, 0f, dp(8)));
        status = new TextView(this);
        status.setTextColor(MUTED);
        status.setTextSize(13);
        status.setPadding(dp(10), 0, 0, 0);
        status.setText("מוכן");
        row2.addView(status, lp(0, 1f, dp(4)));
        bar.addView(row2);
        root.addView(bar);

        // transcript area
        FrameLayout content = new FrameLayout(this);
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.setPadding(dp(18), dp(18), dp(18), dp(90));
        emptyHint = new TextView(this);
        emptyHint.setText("לחץ על \"התחל\" והמלל יתחיל להצטבר כאן. הוא יישאר עד שתלחץ על \"איפוס\".");
        emptyHint.setTextColor(MUTED);
        emptyHint.setTextSize(16);
        inner.addView(emptyHint);
        log = new LinearLayout(this);
        log.setOrientation(LinearLayout.VERTICAL);
        inner.addView(log);
        live = new TextView(this);
        live.setTextColor(MUTED);
        live.setTypeface(null, Typeface.ITALIC);
        live.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        live.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_LTR);
        inner.addView(live);
        scroll.addView(inner);
        content.addView(scroll, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        jumpBtn = button("↓ לטקסט האחרון", ACCENT);
        jumpBtn.setVisibility(View.GONE);
        FrameLayout.LayoutParams jp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        jp.bottomMargin = dp(18);
        content.addView(jumpBtn, jp);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        applyMode();

        // listeners
        startBtn.setOnClickListener(v -> { if (running) stopAll(null); else startAll(); });
        settingsBtn.setOnClickListener(v -> openSettings());
        copyBtn.setOnClickListener(v -> copyAll());
        resetBtn.setOnClickListener(v -> onReset());
        jumpBtn.setOnClickListener(v -> { scrollToEnd(); jumpBtn.setVisibility(View.GONE); });
        scroll.setOnScrollChangeListener((v, x, y, ox, oy) -> { if (atBottom()) jumpBtn.setVisibility(View.GONE); });

        String saved = prefs.getString("lang", "ro-RO");
        for (int i = 0; i < LANGS.length; i++) if (LANGS[i][0].equals(saved)) langSpinner.setSelection(i);
        langSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                prefs.edit().putString("lang", LANGS[position][0]).apply();
                if (langReady && running) {               // switch language on the fly
                    try { if (recognizer != null) recognizer.cancel(); } catch (Exception ignored) { }
                    lastPartial = "";
                    live.setText("");
                    scheduleListen(200);
                }
                langReady = true;
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) { }
        });

        if (apiKey().isEmpty()) {
            setStatus("הזן מפתח Claude בהגדרות כדי לקבל תרגום");
            ui.postDelayed(this::openSettings, 400);
        }
    }

    void applyMode() {
        String m = mode();
        int fs = fontSp();
        for (Block b : blocks) styleBlock(b, m, fs);
        live.setTextSize(fs * (m.equals("orig") ? 1f : 0.78f));
        live.setVisibility(m.equals("tr") ? View.GONE : View.VISIBLE);
    }

    void styleBlock(Block b, String m, int fs) {
        b.orig.setVisibility(m.equals("tr") ? View.GONE : View.VISIBLE);
        b.tr.setVisibility(m.equals("orig") || b.parts.isEmpty() ? View.GONE : View.VISIBLE);
        b.orig.setTextSize(m.equals("orig") ? fs : fs * 0.78f);
        b.orig.setTextColor(m.equals("orig") ? TEXT : MUTED);
        b.tr.setTextSize(fs);
    }

    Block newBlock() {
        Block b = new Block();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.bottomMargin = dp(22);

        b.orig = new TextView(this);
        b.orig.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        b.orig.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG_LTR);
        b.orig.setLineSpacing(0, 1.15f);
        b.orig.setTextIsSelectable(true);

        b.tr = new TextView(this);
        b.tr.setTextColor(TEXT);
        b.tr.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        b.tr.setTextDirection(View.TEXT_DIRECTION_RTL);
        b.tr.setLineSpacing(0, 1.25f);
        b.tr.setPadding(0, dp(6), 0, 0);
        b.tr.setTextIsSelectable(true);

        box.addView(b.orig);
        box.addView(b.tr);
        log.addView(box, p);
        blocks.add(b);
        styleBlock(b, mode(), fontSp());
        emptyHint.setVisibility(View.GONE);
        return b;
    }

    boolean atBottom() {
        View c = scroll.getChildAt(0);
        if (c == null) return true;
        return c.getBottom() - (scroll.getHeight() + scroll.getScrollY()) < dp(80);
    }

    void scrollToEnd() {
        scroll.post(() -> {
            View c = scroll.getChildAt(0);
            if (c != null) scroll.scrollTo(0, Math.max(0, c.getBottom() - scroll.getHeight()));
        });
    }

    /* ---------------- transcript ---------------- */

    void addFinal(String text) {
        text = text.trim();
        if (text.isEmpty()) return;
        long now = System.currentTimeMillis();
        if (text.equals(lastFinal) && now - lastFinalTime < 4000) return;   // engine repeated itself
        lastFinal = text;
        lastFinalTime = now;

        boolean stick = atBottom();
        if (cur == null || now - lastFinalAt > PARA_GAP_MS) cur = newBlock();
        lastFinalAt = now;
        if (cur.origText.length() > 0) cur.origText.append(' ');
        cur.origText.append(text);
        cur.orig.setText(cur.origText);

        if (needsTranslation()) {
            final Block b = cur;
            final int idx = b.parts.size();
            b.parts.add("…");
            renderTr(b);
            int from = Math.max(0, history.size() - 4);
            final String ctx = String.join(" ", history.subList(from, history.size()));
            history.add(text);
            if (history.size() > 20) history.remove(0);
            final String key = apiKey(), mdl = model(), src = text;
            net.execute(() -> {
                String out;
                try {
                    out = key.isEmpty() ? "[חסר מפתח Claude בהגדרות]" : translate(key, mdl, src, ctx);
                } catch (Exception e) {
                    out = "[שגיאת תרגום]";
                    final String msg = String.valueOf(e.getMessage());
                    ui.post(() -> setStatus("שגיאת תרגום: " + (msg.length() > 90 ? msg.substring(0, 90) : msg)));
                }
                final String res = out;
                ui.post(() -> {
                    boolean st = atBottom();
                    b.parts.set(idx, res);
                    renderTr(b);
                    if (st) scrollToEnd();
                });
            });
        }
        if (stick) scrollToEnd(); else jumpBtn.setVisibility(View.VISIBLE);
    }

    void renderTr(Block b) {
        b.tr.setText(String.join(" ", b.parts));
        styleBlock(b, mode(), fontSp());
    }

    String translate(String key, String mdl, String text, String ctx) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("https://api.anthropic.com/v1/messages").openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("content-type", "application/json");
        c.setRequestProperty("x-api-key", key);
        c.setRequestProperty("anthropic-version", "2023-06-01");

        JSONObject msg = new JSONObject();
        msg.put("role", "user");
        msg.put("content", (ctx.isEmpty() ? "" : "Earlier context (do not translate): " + ctx + "\n\n") + "Translate: " + text);
        JSONObject body = new JSONObject();
        body.put("model", mdl);
        body.put("max_tokens", 800);
        body.put("system", SYSTEM_PROMPT);
        body.put("messages", new JSONArray().put(msg));

        try (OutputStream os = c.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        String resp = readAll(code >= 400 ? c.getErrorStream() : c.getInputStream());
        c.disconnect();
        if (code >= 400) {
            if (code == 401) throw new IOException("מפתח Claude שגוי");
            throw new IOException(code + " " + (resp.length() > 120 ? resp.substring(0, 120) : resp));
        }
        JSONArray content = new JSONObject(resp).getJSONArray("content");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < content.length(); i++) sb.append(content.getJSONObject(i).optString("text", ""));
        return sb.toString().trim();
    }

    static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toString("UTF-8");
    }

    /* ---------------- speech engine ---------------- */

    void startAll() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 7);
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus("לא נמצא שירות זיהוי דיבור. ודא שאפליקציית Google מותקנת ומעודכנת.");
            return;
        }
        running = true;
        clientErrors = 0;
        lastPartial = "";
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mute(true);
        startBtn.setText("■ עצור");
        startBtn.setBackground(bg(DANGER, 0));
        setStatus(needsTranslation() && apiKey().isEmpty() ? "מאזין… (בלי תרגום: חסר מפתח Claude)" : "מאזין…");
        listen();
    }

    void stopAll(String message) {
        running = false;
        ui.removeCallbacks(listenRunnable);
        destroyRecognizer();
        if (!lastPartial.isEmpty()) {     // keep words that were still being recognized
            addFinal(lastPartial);
            lastPartial = "";
        }
        live.setText("");
        ui.postDelayed(() -> { if (!running) mute(false); }, 500);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        startBtn.setText("▶ התחל");
        startBtn.setBackground(bg(ACCENT, 0));
        setStatus(message != null ? message : "עצור");
    }

    void destroyRecognizer() {
        if (recognizer == null) return;
        try { recognizer.cancel(); } catch (Exception ignored) { }
        try { recognizer.destroy(); } catch (Exception ignored) { }
        recognizer = null;
    }

    void scheduleListen(long ms) {
        ui.removeCallbacks(listenRunnable);
        if (running) ui.postDelayed(listenRunnable, ms);
    }

    void listen() {
        if (!running) return;
        if (recognizer == null) {
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            recognizer.setRecognitionListener(this);
        }
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang());
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, lang());
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L);
        try {
            recognizer.startListening(i);
        } catch (Exception e) {
            destroyRecognizer();
            scheduleListen(300);
        }
    }

    void mute(boolean on) {
        if (on == muted || audio == null) return;
        for (int s : MUTE_STREAMS) {
            try {
                audio.adjustStreamVolume(s, on ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE, 0);
            } catch (Exception ignored) { }   // some streams can't be changed under Do Not Disturb
        }
        muted = on;
    }

    static String first(Bundle b) {
        if (b == null) return "";
        ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        return (r == null || r.isEmpty() || r.get(0) == null) ? "" : r.get(0).trim();
    }

    @Override
    public void onPartialResults(Bundle b) {
        String t = first(b);
        if (t.isEmpty()) return;
        lastPartial = t;
        boolean st = atBottom();
        live.setText(t);
        if (st) scrollToEnd();
    }

    @Override
    public void onResults(Bundle b) {
        String t = first(b);
        // some phones cut the last word from the final result: keep the fuller live text
        if (lastPartial.length() > t.length() && lastPartial.startsWith(t)) t = lastPartial;
        if (t.isEmpty()) t = lastPartial;
        lastPartial = "";
        live.setText("");
        clientErrors = 0;
        addFinal(t);
        scheduleListen(0);   // listen again right away
    }

    @Override
    public void onError(int error) {
        if (!running) return;
        switch (error) {
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                if (!lastPartial.isEmpty()) { addFinal(lastPartial); lastPartial = ""; live.setText(""); }
                scheduleListen(0);
                break;
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                destroyRecognizer();
                scheduleListen(250);
                break;
            case SpeechRecognizer.ERROR_CLIENT:
                if (++clientErrors > 3) { destroyRecognizer(); clientErrors = 0; }
                scheduleListen(150);
                break;
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
            case SpeechRecognizer.ERROR_SERVER:
                setStatus("בעיית רשת בזיהוי הדיבור, מנסה שוב…");
                scheduleListen(1000);
                break;
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                stopAll("אין הרשאת מיקרופון. אשר אותה בהגדרות הטלפון.");
                break;
            case 12:   // ERROR_LANGUAGE_NOT_SUPPORTED
            case 13:   // ERROR_LANGUAGE_UNAVAILABLE
                stopAll("השפה הזו לא זמינה בזיהוי הדיבור בטלפון הזה.");
                break;
            case 10:   // ERROR_TOO_MANY_REQUESTS
                scheduleListen(1500);
                break;
            case 11:   // ERROR_SERVER_DISCONNECTED
                destroyRecognizer();
                scheduleListen(300);
                break;
            default:
                scheduleListen(300);
        }
    }

    @Override public void onReadyForSpeech(Bundle params) { if (running && status.getText().toString().startsWith("בעיית רשת")) setStatus("מאזין…"); }
    @Override public void onBeginningOfSpeech() { }
    @Override public void onRmsChanged(float rmsdB) { }
    @Override public void onBufferReceived(byte[] buffer) { }
    @Override public void onEndOfSpeech() { }
    @Override public void onEvent(int eventType, Bundle params) { }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 7) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) startAll();
            else setStatus("בלי הרשאת מיקרופון אי אפשר לתמלל.");
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (running) stopAll("נעצר כי האפליקציה ירדה לרקע. לחץ \"התחל\" כדי להמשיך.");
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        running = false;
        ui.removeCallbacksAndMessages(null);
        destroyRecognizer();
        mute(false);
        net.shutdownNow();
    }

    /* ---------------- buttons ---------------- */

    void onReset() {
        if (!resetArmed) {
            resetArmed = true;
            resetBtn.setText("לחץ שוב לאישור");
            resetBtn.setBackground(bg(DANGER, 0));
            ui.postDelayed(disarmReset, 3000);
            return;
        }
        ui.removeCallbacks(disarmReset);
        disarmReset.run();
        log.removeAllViews();
        blocks.clear();
        history.clear();
        cur = null;
        lastFinal = "";
        lastFinalAt = 0;
        live.setText("");
        emptyHint.setVisibility(View.VISIBLE);
        jumpBtn.setVisibility(View.GONE);
    }

    void copyAll() {
        StringBuilder sb = new StringBuilder();
        for (Block b : blocks) {
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(b.origText);
            if (!b.parts.isEmpty()) sb.append('\n').append(String.join(" ", b.parts));
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("transcript", sb.toString()));
        Toast.makeText(this, "הועתק ללוח", Toast.LENGTH_SHORT).show();
    }

    TextView label(String s) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextColor(MUTED);
        t.setTextSize(14);
        t.setPadding(0, dp(14), 0, dp(4));
        return t;
    }

    void openSettings() {
        LinearLayout f = new LinearLayout(this);
        f.setOrientation(LinearLayout.VERTICAL);
        f.setPadding(dp(22), dp(8), dp(22), dp(8));
        f.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        f.addView(label("מפתח Claude API (נשמר רק בטלפון הזה)"));
        EditText key = new EditText(this);
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setHint("sk-ant-...");
        key.setText(apiKey());
        key.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        key.setTextDirection(View.TEXT_DIRECTION_LTR);
        f.addView(key);

        f.addView(label("מודל"));
        EditText mdl = new EditText(this);
        mdl.setText(model());
        mdl.setTextDirection(View.TEXT_DIRECTION_LTR);
        f.addView(mdl);

        CheckBox tr = new CheckBox(this);
        tr.setText("לתרגם לעברית");
        tr.setChecked(translateOn());
        tr.setPadding(0, dp(10), 0, 0);
        f.addView(tr);

        f.addView(label("תצוגה"));
        RadioGroup rg = new RadioGroup(this);
        String[][] modes = {{"both", "מקור + תרגום"}, {"tr", "תרגום בלבד"}, {"orig", "מקור בלבד"}};
        for (int i = 0; i < modes.length; i++) {
            RadioButton r = new RadioButton(this);
            r.setId(1000 + i);
            r.setText(modes[i][1]);
            rg.addView(r);
            if (modes[i][0].equals(mode())) rg.check(r.getId());
        }
        f.addView(rg);

        final TextView fsLabel = label("גודל טקסט: " + fontSp());
        f.addView(fsLabel);
        SeekBar fs = new SeekBar(this);
        fs.setMax(26);
        fs.setProgress(fontSp() - 14);
        fs.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean u) { fsLabel.setText("גודל טקסט: " + (p + 14)); }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        f.addView(fs);

        ScrollView sv = new ScrollView(this);
        sv.addView(f);
        new AlertDialog.Builder(this)
                .setTitle("הגדרות")
                .setView(sv)
                .setPositiveButton("שמור", (d, w) -> {
                    int sel = rg.getCheckedRadioButtonId() - 1000;
                    prefs.edit()
                            .putString("apikey", key.getText().toString().trim())
                            .putString("model", mdl.getText().toString().trim())
                            .putBoolean("translate", tr.isChecked())
                            .putString("mode", modes[sel >= 0 && sel < modes.length ? sel : 0][0])
                            .putInt("fs", fs.getProgress() + 14)
                            .apply();
                    applyMode();
                    if (!running) setStatus(apiKey().isEmpty() && translateOn() ? "חסר מפתח Claude לתרגום" : "מוכן");
                })
                .setNegativeButton("ביטול", null)
                .show();
    }
}
