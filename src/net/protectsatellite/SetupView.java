// SPDX-License-Identifier: Apache-2.0
package net.protectsatellite;

import android.app.*;
import android.content.Context;
import android.graphics.Rect;
import android.os.Bundle;
import android.text.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import me.jxl.kiosk.plugins.KsTheme;

/** Stock-SDK native setup renderer. Shared workflow has no Android dependency. */
final class SetupView extends FrameLayout implements Application.ActivityLifecycleCallbacks {
    private enum Category { CONNECT, DOORBELL, VIEW, AUDIO, HA }
    private final SetupController controller;
    private final Runnable closeAction;
    private final Runnable savedAction;
    private final Runnable backgroundAction;
    private final HaLocks locks;
    private final Map<String, Object> preferences = new HashMap<>();
    private final List<CheckBox> checks = new ArrayList<>();
    private final List<Spinner> selectors = new ArrayList<>();
    private final Map<Category, Button> tabs = new EnumMap<>(Category.class);
    private final Map<Category, View> panels = new EnumMap<>(Category.class);
    private Category current = Category.CONNECT;
    private KsTheme theme;
    private final List<TextView> labels = new ArrayList<>();
    private final List<EditText> inputs = new ArrayList<>();
    private final List<Button> buttons = new ArrayList<>();
    private final EditText console, key;
    private final LinearLayout root;
    private LinearLayout crop;
    private final TextView status, certificate, doorbellHint;
    private final Button validate, accept, save;
    private final Spinner cameras, streams;
    private final Application application;
    private List<DiscoveredCamera> choices = Collections.emptyList();
    private List<String> qualities = Collections.emptyList();
    private TextView initialProblem;
    private boolean updatingStreams;
    private boolean disposed;
    private final Map<String, Object> baselinePreferences = new HashMap<>();
    private final String baselineConsole, baselineKey, baselineCamera, baselineQuality;
    private boolean cameraChanged, qualityChanged;

    SetupView(Context context, KsTheme theme, Map<String, Object> values, String reason, SetupController.Save apply, Runnable closeAction, Runnable savedAction, Runnable backgroundAction, HaLocks locks) {
        super(context); this.theme = theme; this.closeAction = closeAction; this.savedAction = savedAction; this.backgroundAction = backgroundAction; this.locks = locks;
        Settings initial = new Settings(values);
        setBackgroundColor(theme.color("surface")); setClickable(true);
        root = new LinearLayout(context); root.setOrientation(LinearLayout.VERTICAL); addView(root, new LayoutParams(-1, -1));
        LinearLayout header = new LinearLayout(context); header.setPadding(dp(24), dp(7), dp(24), 0);
        TextView title = text("Set up Protect doorbell", 20); title.setPadding(0, dp(2), 0, dp(2)); header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button back = button("Close"); back.setOnClickListener(v -> { dispose(); closeAction.run(); }); header.addView(back); root.addView(header);
        HorizontalScrollView navScroll = new HorizontalScrollView(context); navScroll.setPadding(dp(24), 0, dp(24), 0);
        LinearLayout nav = new LinearLayout(context);
        category(nav, "Connect", Category.CONNECT);
        category(nav, "Doorbell", Category.DOORBELL);
        category(nav, "View", Category.VIEW);
        category(nav, "Audio", Category.AUDIO);
        category(nav, "Home Assistant", Category.HA);
        navScroll.addView(nav); root.addView(navScroll, new LinearLayout.LayoutParams(-1, -2));
        status = text("", 16); padSides(status); root.addView(status);
        if (!reason.isEmpty()) { initialProblem = text(reason, 16); initialProblem.setTextColor(theme.color("error")); padSides(initialProblem); root.addView(initialProblem); }
        FrameLayout panelHost = new FrameLayout(context); root.addView(panelHost, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout connect = panel(panelHost, Category.CONNECT);
        connect.addView(text("Enter your Protect console hostname or IP and a separate API key, then validate. Validation never starts video or the microphone.", 15));
        console = field(connect, "Console hostname or IP (optional port)", false);
        String origin = Objects.toString(values.get("console"), ""); console.setText(origin.startsWith("https://") ? origin.substring(8) : origin);
        console.setSingleLine(true);
        key = field(connect, "Protect API key", true); key.setText(Objects.toString(values.get("apiKey"), ""));
        validate = button("Validate connection"); connect.addView(validate);
        certificate = text("", 14); certificate.setTextIsSelectable(true); certificate.setVisibility(GONE); connect.addView(certificate);
        accept = button("Accept this certificate and validate"); accept.setVisibility(GONE); connect.addView(accept);

        LinearLayout doorbell = panel(panelHost, Category.DOORBELL);
        doorbellHint = text("Validate the connection to choose a doorbell and an enabled stream.", 15); doorbell.addView(doorbellHint);
        doorbell.addView(text("Doorbell", 17)); cameras = new Spinner(context); doorbell.addView(cameras);
        doorbell.addView(text("Enabled stream", 17)); streams = new Spinner(context); doorbell.addView(streams);

        LinearLayout view = panel(panelHost, Category.VIEW);
        preference(view, "Image sizing", "sizing", initial.sizing, "Fit", "Fill", "Stretch");
        preference(view, "Viewport aspect", "viewport", initial.viewport, "Auto", "4:3", "16:9", "16:10");
        preference(view, "Control placement", "controls", initial.controls, "Top", "Bottom", "Left", "Right");
        preference(view, "Auto-close after inactivity", "autoClose", initial.autoClose, "Off", "30 seconds", "1 minute", "2 minutes", "5 minutes", "10 minutes");
        view.addView(text("Controls reset the timer. Talk holds it; a fresh timeout starts once transmission has stopped.", 14));
        crop = new LinearLayout(context); crop.setOrientation(LinearLayout.VERTICAL); view.addView(crop);
        slider(crop, "Horizontal crop position", "horizontal", Math.round(initial.horizontal * 100), 0, 100, 1);
        slider(crop, "Vertical crop position", "vertical", Math.round(initial.vertical * 100), 0, 100, 1);
        updateCrop();
        slider(view, "Control size (dp)", "controlSize", initial.controlSize, 48, 96, 4);

        LinearLayout audio = panel(panelHost, Category.AUDIO);
        flag(audio, "Start with listening muted", "startMuted", initial.startMuted);
        flag(audio, "Mute listening while talking", "muteWhileTalking", initial.muteWhileTalking);
        flag(audio, "Enable two-way audio", "talkEnabled", initial.talkEnabled);
        slider(audio, "Microphone auto-off (seconds)", "talkLimit", initial.talkLimit, 5, 60, 5);
        audio.addView(text("Other apps may lower their audio while listening or talking. Kiosk Satellite's built-in music is unaffected.", 14));

        LinearLayout homeAssistant = panel(panelHost, Category.HA);
        homeAssistant.addView(text("Lock or gate cover. Green: locked/closed. Red: unlocked/open. Tap toggles without confirmation. Covers must be a door, gate, garage or shutter. Unknown/unavailable is hidden. Uses this kiosk's HA connection.", 14));
        Spinner lockPicker = new Spinner(context); homeAssistant.addView(lockPicker); selectors.add(lockPicker);
        final String savedLock = initial.lockEntity;
        List<String> lockIds = new ArrayList<>(); lockIds.add("");
        List<String> lockNames = new ArrayList<>(); lockNames.add("None — hide control button");
        if (!savedLock.isEmpty()) { lockIds.add(savedLock); lockNames.add("Saved lock or gate — loading name…"); }
        lockPicker.setAdapter(adapter(lockNames)); lockPicker.setSelection(savedLock.isEmpty() ? 0 : 1); preferences.put("lockEntity", savedLock);
        if (!savedLock.isEmpty()) locks.resolveName(savedLock, name -> post(() -> {
            if (disposed || lockIds.size() != 2 || !savedLock.equals(lockIds.get(1))) return;
            lockNames.set(1, name.isEmpty() ? HaLocks.unnamed(savedLock) : name);
            if (lockPicker.getAdapter() instanceof ArrayAdapter) ((ArrayAdapter<?>) lockPicker.getAdapter()).notifyDataSetChanged();
        }));
        lockPicker.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(android.widget.AdapterView<?> p) {}
            public void onItemSelected(android.widget.AdapterView<?> p, View v, int pos, long id) { if (pos >= 0 && pos < lockIds.size()) { preferences.put("lockEntity", lockIds.get(pos)); refreshSave(controller.state()); } }
        });
        TextView lockStatus = text("", 14); homeAssistant.addView(lockStatus);
        Button loadLocks = button("Choose from Home Assistant locks and gates"); homeAssistant.addView(loadLocks);
        loadLocks.setOnClickListener(v -> {
            lockStatus.setText("Loading locks and gates…");
            locks.openPicker((found, error) -> post(() -> {
                if (disposed) return;
                if (!error.isEmpty()) { lockStatus.setText(error); return; }
                String selected = Objects.toString(preferences.get("lockEntity"), "");
                lockIds.clear(); lockNames.clear(); lockIds.add(""); lockNames.add("None — hide control button");
                for (HaLocks.Choice choice : found) { lockIds.add(choice.id); lockNames.add(choice.toString()); }
                if (!selected.isEmpty() && !lockIds.contains(selected)) { lockIds.add(selected); lockNames.add("Saved lock or gate — not listed by Home Assistant"); }
                lockPicker.setAdapter(adapter(lockNames)); lockPicker.setSelection(Math.max(0, lockIds.indexOf(selected)));
                lockStatus.setText(found.isEmpty() ? "No locks or gates returned by Home Assistant" : "Choose a lock or gate, or None to hide the button");
            }));
        });

        LinearLayout footer = new LinearLayout(context); footer.setGravity(Gravity.END); footer.setPadding(dp(24), 0, dp(24), 0);
        save = button("Save"); footer.addView(save); root.addView(footer);
        controller = new SetupController(values, apply, next -> post(() -> { if (!disposed && controllerStateIs(next)) render(next); }));
        baselineConsole = console.getText().toString();
        baselineKey = key.getText().toString();
        baselinePreferences.putAll(preferences);
        baselineCamera = initial.cameraId;
        baselineQuality = initial.quality;
        TextWatcher edits = new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int st, int count, int after) {}
            public void onTextChanged(CharSequence s, int st, int before, int count) { controller.invalidate(); }
            public void afterTextChanged(Editable s) {}
        };
        console.addTextChangedListener(edits); key.addTextChangedListener(edits);
        validate.setOnClickListener(v -> controller.validate(console.getText().toString(), key.getText().toString()));
        accept.setOnClickListener(v -> {
            CertificateProbe.Offer offer = controller.state().certificate;
            if (offer != null) controller.acceptCertificate(offer.fingerprint);
        });
        cameras.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(android.widget.AdapterView<?> parent) {}
            public void onItemSelected(android.widget.AdapterView<?> parent, View v, int position, long id) {
                if (position < 0 || position >= choices.size()) return;
                DiscoveredCamera selected = choices.get(position);
                controller.chooseCamera(selected.id);
                cameraChanged = !baselineCamera.equals(selected.id);
                refreshSave(controller.state());
            }
        });
        streams.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(android.widget.AdapterView<?> parent) {}
            public void onItemSelected(android.widget.AdapterView<?> parent, View v, int position, long id) {
                if (updatingStreams || position < 0 || position > qualities.size()) return;
                String quality = position == 0 ? "" : qualities.get(position - 1);
                if (!quality.equals(controller.state().quality)) controller.chooseQuality(quality);
                qualityChanged = !baselineQuality.equals(quality);
                refreshSave(controller.state());
            }
        });
        save.setOnClickListener(v -> {
            try { controller.preferences(preferences); } catch (Exception e) { status.setText(Failures.describe(e, "Invalid settings")); return; }
            int at = cameras.getSelectedItemPosition();
            if (controller.canSavePreferences() ? controller.savePreferences() : at >= 0 && at < choices.size() && controller.select(choices.get(at).id, Objects.toString(controller.values().get("cameraAddress"), ""))) {
                dispose(); savedAction.run();
            }
        });
        Context app = context.getApplicationContext(); application = app instanceof Application ? (Application) app : null;
        if (application != null) application.registerActivityLifecycleCallbacks(this);
        current = initial.cameraId.isEmpty() ? Category.CONNECT : Category.DOORBELL;
        show(current);
        render(controller.state());
        if (!initial.cameraId.isEmpty()) controller.validate(console.getText().toString(), key.getText().toString());
    }

    private void category(LinearLayout nav, String label, Category category) {
        Button button = button(label); button.setOnClickListener(v -> show(category)); tabs.put(category, button); nav.addView(button);
    }
    private LinearLayout panel(FrameLayout host, Category category) {
        ScrollView scroll = new ScrollView(getContext());
        LinearLayout content = new LinearLayout(getContext()); content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(12), dp(24), dp(24)); scroll.addView(content, new ScrollView.LayoutParams(-1, -1));
        host.addView(scroll, new FrameLayout.LayoutParams(-1, -1)); panels.put(category, scroll); return content;
    }
    private void show(Category category) {
        current = category;
        for (Category item : Category.values()) {
            View panel = panels.get(item); if (panel != null) panel.setVisibility(item == category ? VISIBLE : GONE);
            Button tab = tabs.get(item); if (tab != null) styleActionButton(tab, item == category);
        }
    }
    private boolean controllerStateIs(SetupController.State state) { return controller.state() == state; }
    private void render(SetupController.State state) {
        boolean ready = controller.validated();
        boolean offer = state.certificate != null;
        status.setText(state.message); status.setTextColor(theme.color(state.error ? "error" : "onSurface"));
        validate.setEnabled(!state.busy); validate.setText(state.busy ? "Validating…" : "Validate connection");
        certificate.setVisibility(offer ? VISIBLE : GONE); accept.setVisibility(offer ? VISIBLE : GONE);
        certificate.setText(offer ? state.certificate.details : "");
        doorbellHint.setVisibility(ready ? GONE : VISIBLE);
        if (choices != state.cameras) {
            choices = state.cameras;
            List<String> names = new ArrayList<>(); int selected = 0;
            String saved = Objects.toString(controller.values().get("cameraId"), "");
            for (int i = 0; i < choices.size(); i++) {
                DiscoveredCamera c = choices.get(i); names.add(c.name);
                if (c.id.equals(saved)) selected = i;
            }
            ArrayAdapter<String> adapter = adapter(names);
            cameras.setAdapter(adapter); if (!names.isEmpty()) cameras.setSelection(selected);
        }
        if (qualities != state.streams) {
            qualities = state.streams; List<String> names = new ArrayList<>(); names.add(qualities.isEmpty() ? "No enabled streams" : "Select an enabled stream"); names.addAll(qualities);
            updatingStreams = true; streams.setAdapter(adapter(names));
            streams.setSelection(state.quality.isEmpty() ? 0 : qualities.indexOf(state.quality) + 1); updatingStreams = false;
        }
        refreshSave(state);
        cameras.setEnabled(ready && !offer && !choices.isEmpty()); streams.setEnabled(ready && !state.busy && !state.error && !qualities.isEmpty());
    }
    /** Grey Save for an established connection until something is actually changed; first-time setup stays saveable. */
    private boolean hasChanges() {
        return !baselineConsole.equals(console.getText().toString()) || !baselineKey.equals(key.getText().toString())
                || !baselinePreferences.equals(preferences) || cameraChanged || qualityChanged;
    }
    private void refreshSave(SetupController.State state) {
        if (save == null || controller == null) return;
        boolean valid = controller.canSavePreferences() || !state.busy && !state.error && state.certificate == null
                && !choices.isEmpty() && state.streams.contains(state.quality);
        save.setEnabled(valid && (baselineCamera.isEmpty() || hasChanges()));
        save.setAlpha(save.isEnabled() ? 1f : .5f);
    }
    private void preference(LinearLayout parent, String title, String key, String value, String... options) {
        parent.addView(text(title, 16)); Spinner spinner = new Spinner(getContext()); selectors.add(spinner);
        spinner.setAdapter(adapter(Arrays.asList(options))); spinner.setSelection(Arrays.asList(options).indexOf(value));
        preferences.put(key, value); parent.addView(spinner);
        spinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(android.widget.AdapterView<?> p) {}
            public void onItemSelected(android.widget.AdapterView<?> p, View v, int at, long id) { if (at >= 0 && at < options.length) { preferences.put(key, options[at]); if ("sizing".equals(key)) updateCrop(); refreshSave(controller.state()); } }
        });
    }
    private void updateCrop() { if (crop != null) crop.setVisibility("Fill".equals(preferences.get("sizing")) ? VISIBLE : GONE); }
    private final List<SeekBar> sliders = new ArrayList<>();
    private void slider(LinearLayout parent, String title, String key, int value, int min, int max, int step) {
        TextView label = text(title + ": " + value, 16); parent.addView(label);
        SeekBar slider = new SeekBar(getContext()); sliders.add(slider); slider.setMax((max - min) / step); slider.setProgress((value - min) / step); theme.styleSlider(slider);
        preferences.put(key, value); parent.addView(slider);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar s) {} public void onStopTrackingTouch(SeekBar s) {}
            public void onProgressChanged(SeekBar s, int p, boolean user) { if (user) { int n = min + p * step; preferences.put(key, n); label.setText(title + ": " + n); refreshSave(controller.state()); } }
        });
    }
    private void flag(LinearLayout parent, String label, String key, boolean value) {
        CheckBox check = new CheckBox(getContext()); checks.add(check); check.setText(label); theme.styleText(check, 16, 400, "onSurface");
        check.setButtonTintList(android.content.res.ColorStateList.valueOf(theme.color("primary"))); check.setChecked(value); parent.addView(check); preferences.put(key, value);
        check.setOnCheckedChangeListener((b, selected) -> { preferences.put(key, selected); refreshSave(controller.state()); });
    }
    private ArrayAdapter<String> adapter(List<String> names) {
            ArrayAdapter<String> adapter = new ArrayAdapter<String>(getContext(), android.R.layout.simple_spinner_item, names) {
                public View getView(int position, View convertView, ViewGroup parent) {
                    return styleChoice(super.getView(position, convertView, parent));
                }
                public View getDropDownView(int position, View convertView, ViewGroup parent) {
                    return styleChoice(super.getDropDownView(position, convertView, parent));
                }
            };
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            return adapter;
    }
    private EditText field(LinearLayout content, String label, boolean secret) {
        content.addView(text(label, 16)); EditText input = new EditText(getContext()); inputs.add(input); styleInput(input);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT | (secret ? android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD : android.text.InputType.TYPE_TEXT_VARIATION_URI));
        input.setSingleLine(true);
        // setSingleLine can replace the transformation method. Apply password
        // masking last, and never put the secret into saved view/autofill state.
        if (secret) {
            input.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance());
            input.setSaveEnabled(false);
            if (android.os.Build.VERSION.SDK_INT >= 26) input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        }
        content.addView(input); return input;
    }
    private View styleChoice(View view) {
        if (view instanceof TextView) {
            ThemeUi.choice((TextView) view, theme);
        }
        return view;
    }
    private TextView text(String value, int size) { TextView t = new TextView(getContext()); t.setText(value); theme.styleText(t, size, size >= 20 ? 600 : 400, "onSurface"); t.setPadding(0, dp(6), 0, dp(6)); labels.add(t); return t; }
    private Button button(String value) { Button b = new Button(getContext()); b.setText(value); styleActionButton(b, true); buttons.add(b); return b; }
    /** Pill buttons with tighter vertical metrics so the header, tabs and footer use less of the visible screen. */
    private void styleActionButton(Button button, boolean filled) {
        theme.stylePill(button, filled);
        button.setIncludeFontPadding(false);
        button.setPadding(dp(16), dp(5), dp(16), dp(5));
        button.setMinHeight(dp(44)); button.setMinimumHeight(dp(44));
    }
    private void styleInput(EditText input) {
        theme.styleText(input, 16, 400, "onSurface"); input.setHintTextColor(theme.color("onSurfaceVariant"));
        input.setBackground(ThemeUi.surface(theme, "surfaceContainerHigh", theme.radiusControl())); input.setPadding(dp(12), dp(8), dp(12), dp(8));
    }
    void applyTheme(KsTheme next) {
        theme = next; setBackgroundColor(theme.color("surface"));
        for (TextView label : labels) theme.styleText(label, label.getTextSize() / getResources().getDisplayMetrics().scaledDensity, label.getTextSize() / getResources().getDisplayMetrics().scaledDensity >= 20 ? 600 : 400, "onSurface");
        for (EditText input : inputs) styleInput(input);
        for (Button button : buttons) styleActionButton(button, true);
        for (CheckBox check : checks) { theme.styleText(check, 16, 400, "onSurface"); check.setButtonTintList(android.content.res.ColorStateList.valueOf(theme.color("primary"))); }
        for (SeekBar slider : sliders) theme.styleSlider(slider);
        for (Spinner spinner : selectors) if (spinner.getAdapter() instanceof ArrayAdapter) ((ArrayAdapter<?>) spinner.getAdapter()).notifyDataSetChanged();
        if (initialProblem != null) initialProblem.setTextColor(theme.color("error"));
        if (cameras.getAdapter() instanceof ArrayAdapter) ((ArrayAdapter<?>) cameras.getAdapter()).notifyDataSetChanged();
        if (streams.getAdapter() instanceof ArrayAdapter) ((ArrayAdapter<?>) streams.getAdapter()).notifyDataSetChanged();
        show(current); render(controller.state());
    }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private void padSides(View view) { view.setPadding(dp(24), view.getPaddingTop(), dp(24), view.getPaddingBottom()); }
    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        fitVisibleArea();
    }
    /** The full-screen overlay covers the system bar; keep the Save footer in the visible area. */
    @SuppressWarnings("deprecation")
    private void fitVisibleArea() {
        int obscured = 0;
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            WindowManager windows = (WindowManager) getContext().getSystemService(Context.WINDOW_SERVICE);
            if (windows != null) obscured = windows.getCurrentWindowMetrics().getWindowInsets()
                .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom;
        } else {
            WindowInsets insets = getRootWindowInsets();
            if (insets != null) obscured = insets.getSystemWindowInsetBottom();
        }
        Rect visible = new Rect(); getWindowVisibleDisplayFrame(visible);
        int[] origin = new int[2]; getLocationOnScreen(origin);
        obscured = Math.max(obscured, origin[1] + getHeight() - visible.bottom);
        root.setPadding(0, 0, 0, Math.min(Math.max(obscured, 0), dp(16)));
    }
    void cancelWork() { controller.close(); }
    void dispose() { if (disposed) return; disposed = true; controller.close(); locks.closePicker(); key.setText(""); if (application != null) application.unregisterActivityLifecycleCallbacks(this); }
    @Override protected void onDetachedFromWindow() { dispose(); super.onDetachedFromWindow(); }
    public void onActivityPaused(Activity a) { controller.close(); post(() -> { dispose(); backgroundAction.run(); }); }
    public void onActivityStopped(Activity a) { onActivityPaused(a); }
    public void onActivityDestroyed(Activity a) { onActivityPaused(a); }
    public void onActivityCreated(Activity a, Bundle state) {}
    public void onActivityStarted(Activity a) {}
    public void onActivityResumed(Activity a) {}
    public void onActivitySaveInstanceState(Activity a, Bundle state) {}
}
