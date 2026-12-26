package dev.pgrazor;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Quest list and farm controls. Fetching is owned by {@link RareCandy}, not by this dialog. */
public final class RareCandyDialog {
    private RareCandyDialog() {}

    public static void show(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Context ui = Theme.wrap(activity);
        State state = new State();
        state.activity = activity;

        LinearLayout body = new LinearLayout(ui);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = Theme.dp(ui, 16);
        body.setPadding(pad, pad, pad, pad);

        state.toggle = new CheckBox(ui);
        state.toggle.setText("Enable Rare Candy farm");
        state.toggle.setChecked(RareCandy.enabled());
        body.addView(state.toggle);

        TextView help = new TextView(ui);
        help.setText("Walk is the default. At each quest stop the farm spins only that PokéStop; "
            + "it never catches or spins a nearby alternative. Teleport requires confirmation.\n"
            + "Quests refresh every 60 seconds, including while this dialog is closed.");
        help.setTextSize(12);
        help.setTextColor(Theme.muted());
        help.setPadding(0, 0, 0, Theme.dp(ui, 12));
        body.addView(help);

        LinearLayout controls = new LinearLayout(ui);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        state.startStop = button(ui, "Start");
        state.startStop.setOnClickListener(v -> startStop(state));
        controls.addView(state.startStop, new LinearLayout.LayoutParams(0, Theme.dp(ui, 48), 1f));
        state.travel = button(ui, travelLabel());
        state.travel.setOnClickListener(v -> {
            if (Control.rareCandyRunning()) { toast(activity, "Stop the farm before changing travel."); return; }
            Control.rareCandySetTravel(Control.rareCandyTravel() == RareCandyController.Travel.WALK
                ? RareCandyController.Travel.TELEPORT : RareCandyController.Travel.WALK);
            refresh(state);
        });
        controls.addView(state.travel, new LinearLayout.LayoutParams(0, Theme.dp(ui, 48), 1f));
        state.sort = button(ui, sortLabel());
        state.sort.setOnClickListener(v -> { Control.rareCandyCycleSort(); refresh(state); });
        controls.addView(state.sort, new LinearLayout.LayoutParams(0, Theme.dp(ui, 48), 1f));
        body.addView(controls);

        state.loop = new CheckBox(ui);
        state.loop.setText("Repeat the loaded quest list");
        state.loop.setChecked(Control.rareCandyLoop());
        state.loop.setOnCheckedChangeListener((button, checked) -> {
            if (checked != Control.rareCandyLoop()) Control.rareCandySetLoop(checked);
        });
        body.addView(state.loop);

        state.status = new TextView(ui);
        state.status.setTextSize(12);
        state.status.setTextColor(Theme.muted());
        state.status.setPadding(0, 0, 0, Theme.dp(ui, 8));
        body.addView(state.status);

        state.farmStatus = new TextView(ui);
        state.farmStatus.setTextSize(13);
        state.farmStatus.setTextColor(Theme.accent());
        state.farmStatus.setPadding(0, 0, 0, Theme.dp(ui, 12));
        body.addView(state.farmStatus);

        state.questList = new LinearLayout(ui);
        state.questList.setOrientation(LinearLayout.VERTICAL);
        body.addView(state.questList);

        ScrollView scroll = new ScrollView(ui);
        scroll.addView(body);
        AlertDialog dialog = Theme.builder(ui)
            .setTitle("Rare Candy Farm")
            .setView(scroll)
            .setPositiveButton("Close", null)
            .create();
        state.dialog = dialog;

        state.toggle.setOnCheckedChangeListener((button, on) -> {
            if (on != RareCandy.enabled()) {
                RareCandy.setEnabled(on);
                if (on) RareCandy.refreshNow();
            }
            refresh(state);
        });

        dialog.setOnShowListener(d -> {
            Theme.style(body);
            Theme.chrome(dialog);
            Theme.card(dialog);
            RareCandy.addListener(state.listener);
            refresh(state);
            state.handler.post(state.poll);
        });
        DialogLifecycle.bind(activity, dialog, () -> cleanup(state));
        dialog.show();
    }

    private static String travelLabel() {
        return Control.rareCandyTravel() == RareCandyController.Travel.WALK ? "Travel: Walk" : "Travel: Teleport";
    }

    private static String sortLabel() {
        switch (Control.rareCandySortMode()) {
            case RareCandyController.SORT_CANDY: return "Sort: Candy";
            case RareCandyController.SORT_NAME: return "Sort: Name";
            default: return "Sort: Nearest";
        }
    }

    private static Button button(Context ui, String label) {
        Button button = new Button(ui);
        button.setText(label);
        button.setAllCaps(false);
        return button;
    }

    private static void startStop(State state) {
        Activity activity = state.activity;
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (Control.rareCandyRunning()) {
            Control.stopRareCandy();
            refresh(state);
            return;
        }
        if (!RareCandy.enabled()) { toast(activity, "Enable Rare Candy farm first."); return; }
        if (Control.rareCandyTravel() == RareCandyController.Travel.WALK) {
            Control.startRareCandy();
            refresh(state);
            return;
        }
        RareCandyData.Snapshot snapshot = RareCandy.snapshot();
        if (snapshot == null || snapshot.entries.isEmpty()) {
            toast(activity, "Load a quest before choosing teleport.");
            return;
        }
        // Use the same ordered, uncompleted quest that Start(WALK) would select. Confirming the
        // first raw feed row could otherwise teleport somewhere different from the farm's order.
        RareCandyData.Entry first = Control.rareCandyNextQuest();
        if (first == null) {
            toast(activity, "No uncompleted quest is ready to start.");
            return;
        }
        TeleportDialog.confirm(activity, first.lat, first.lng, (lat, lon) -> {
            Control.startRareCandyAt(first, RareCandyController.Travel.TELEPORT, true);
            refresh(state);
            return true;
        });
    }

    private static final class State {
        Activity activity;
        AlertDialog dialog;
        CheckBox toggle, loop;
        Button startStop, travel, sort;
        TextView status, farmStatus;
        LinearLayout questList;
        final Handler handler = new Handler(Looper.getMainLooper());
        final RareCandy.Listener listener;
        State() {
            listener = () -> handler.post(() -> { if (!closed) refresh(this); });
        }
        RareCandyData.Snapshot shownSnapshot;
        String shownError = "";
        boolean closed;
        final Runnable poll = new Runnable() {
            public void run() {
                if (closed || dialog == null || !dialog.isShowing()) return;
                refresh(State.this);
                handler.postDelayed(this, 500);
            }
        };
    }

    private static void refresh(State state) {
        if (state.closed || state.dialog == null) return;
        boolean enabled = RareCandy.enabled();
        state.toggle.setChecked(enabled);
        state.startStop.setText(Control.rareCandyRunning() ? "Stop" : "Start");
        state.travel.setText(travelLabel());
        state.sort.setText(sortLabel());
        state.loop.setChecked(Control.rareCandyLoop());
        state.farmStatus.setText(Control.rareCandyStatus());

        RareCandyData.Snapshot snapshot = RareCandy.snapshot();
        String error = RareCandy.error();
        if (!enabled) {
            state.status.setText("Rare Candy farm is off.");
            state.status.setTextColor(Theme.muted());
        } else if (snapshot == null && RareCandy.fetching()) {
            state.status.setText("Loading quests...");
            state.status.setTextColor(Theme.muted());
        } else if (snapshot == null && !error.isEmpty()) {
            state.status.setText(error + " Retrying in 60 s.");
            state.status.setTextColor(Theme.muted());
        } else if (snapshot == null) {
            state.status.setText("Loading quests...");
            state.status.setTextColor(Theme.muted());
        } else {
            long ageSec = Math.max(0, (System.currentTimeMillis() - snapshot.fetchedAt) / 1000);
            String age = ageSec < 60 ? ageSec + "s ago" : (ageSec / 60) + "m ago";
            state.status.setText(snapshot.entries.size() + " quest" + (snapshot.entries.size() == 1 ? "" : "s")
                + " · Updated " + age + (error.isEmpty() ? "" : " · " + error));
            state.status.setTextColor(Theme.muted());
        }
        if (snapshot != state.shownSnapshot || !error.equals(state.shownError) || !enabled) {
            state.shownSnapshot = snapshot;
            state.shownError = error;
            rebuildList(state, snapshot, enabled);
        }
    }

    private static void rebuildList(State state, RareCandyData.Snapshot snapshot, boolean enabled) {
        Context ui = state.questList.getContext();
        state.questList.removeAllViews();
        if (!enabled) return;
        if (snapshot == null || snapshot.entries.isEmpty()) return;
        double lat = Control.currentLatitude(), lon = Control.currentLongitude();
        boolean located = Double.isFinite(lat) && Double.isFinite(lon);
        for (RareCandyData.Entry entry : snapshot.entries) {
            addQuestRow(ui, state, entry, lat, lon, located);
        }
    }

    private static void addQuestRow(Context ui, State state, RareCandyData.Entry entry,
                                    double currentLat, double currentLon, boolean hasLocation) {
        LinearLayout row = new LinearLayout(ui);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(Theme.dp(ui, 64));
        row.setPadding(Theme.dp(ui, 8), Theme.dp(ui, 10), Theme.dp(ui, 8), Theme.dp(ui, 10));
        row.setClickable(true);
        row.setFocusable(true);

        TextView candyBadge = new TextView(ui);
        candyBadge.setText("×" + entry.candyAmount);
        candyBadge.setTextSize(16);
        candyBadge.setTypeface(Theme.medium());
        candyBadge.setTextColor(Theme.accent());
        candyBadge.setGravity(Gravity.CENTER);
        candyBadge.setMinimumWidth(Theme.dp(ui, 40));
        row.addView(candyBadge);

        LinearLayout texts = new LinearLayout(ui);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(0, 0, Theme.dp(ui, 4), 0);
        TextView taskView = new TextView(ui);
        taskView.setText(taskText(entry));
        taskView.setTextSize(Theme.TYPE_BODY);
        taskView.setTypeface(Theme.medium());
        taskView.setTextColor(Theme.ink());
        taskView.setMaxLines(3);
        taskView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(taskView);
        TextView nameView = new TextView(ui);
        nameView.setText(entry.stopName.isEmpty() ? "Unknown PokéStop" : entry.stopName);
        nameView.setTextSize(Theme.TYPE_MICRO);
        nameView.setTextColor(Theme.muted());
        nameView.setPadding(0, Theme.dp(ui, 3), 0, 0);
        nameView.setMaxLines(1);
        nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(nameView);
        if (hasLocation) {
            TextView distView = new TextView(ui);
            distView.setText(RareCandyData.formatDistance(RareCandyData.distanceKm(currentLat, currentLon, entry.lat, entry.lng)));
            distView.setTextSize(11);
            distView.setTextColor(Theme.accent());
            distView.setPadding(0, Theme.dp(ui, 2), 0, 0);
            texts.addView(distView);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        row.setBackground(SettingsUi.ripple(SettingsUi.cardBackground(ui)));
        row.setOnClickListener(v -> showQuestActions(state, entry));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = Theme.dp(ui, Theme.SPACE_3);
        state.questList.addView(row, params);
    }

    private static String taskText(RareCandyData.Entry entry) {
        return entry.task.isEmpty() ? "Task details unavailable" : entry.task;
    }

    private static void showQuestActions(State state, RareCandyData.Entry entry) {
        Activity activity = state.activity;
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (!RareCandy.enabled()) { toast(activity, "Enable Rare Candy farm first."); return; }
        Context ui = Theme.wrap(activity);
        LinearLayout body = new LinearLayout(ui);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = Theme.dp(ui, 16);
        body.setPadding(pad, pad, pad, pad);
        TextView taskLine = new TextView(ui);
        taskLine.setText(taskText(entry));
        taskLine.setTextSize(Theme.TYPE_SECTION);
        taskLine.setTypeface(Theme.medium());
        taskLine.setTextColor(Theme.ink());
        taskLine.setPadding(0, 0, 0, Theme.dp(ui, 8));
        body.addView(taskLine);
        TextView title = new TextView(ui);
        title.setText(entry.stopName.isEmpty() ? "Unknown PokéStop" : entry.stopName);
        title.setTextSize(Theme.TYPE_MICRO);
        title.setTextColor(Theme.muted());
        body.addView(title);
        TextView rewardLine = new TextView(ui);
        rewardLine.setText(entry.rewardText);
        rewardLine.setTextSize(13);
        body.addView(rewardLine);

        LinearLayout actions = new LinearLayout(ui);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, Theme.dp(ui, 12), 0, 0);
        Button walk = button(ui, "Walk farm");
        Button teleport = button(ui, "Teleport farm");
        Button copy = button(ui, "Copy coords");
        actions.addView(walk, new LinearLayout.LayoutParams(0, Theme.dp(ui, 48), 1f));
        actions.addView(teleport, new LinearLayout.LayoutParams(0, Theme.dp(ui, 48), 1f));
        actions.addView(copy, new LinearLayout.LayoutParams(0, Theme.dp(ui, 48), 1f));
        body.addView(actions);

        AlertDialog detail = Theme.builder(ui).setTitle("Quest").setView(body)
            .setNegativeButton("Close", null).create();
        detail.setOnShowListener(d -> {
            Theme.style(body);
            taskLine.setTextColor(Theme.ink());
            title.setTextColor(Theme.muted());
            Theme.chrome(detail);
            walk.setOnClickListener(v -> {
                Control.startRareCandyAt(entry, RareCandyController.Travel.WALK, false);
                detail.dismiss();
                refresh(state);
            });
            teleport.setOnClickListener(v -> TeleportDialog.confirm(activity, entry.lat, entry.lng, (lat, lon) -> {
                Control.startRareCandyAt(entry, RareCandyController.Travel.TELEPORT, true);
                detail.dismiss();
                refresh(state);
                return true;
            }));
            copy.setOnClickListener(v -> {
                CoordinateClipboard.copy(activity, entry.lat, entry.lng, "Coordinates copied.");
                toast(activity, CoordinateClipboard.text(entry.lat, entry.lng));
                detail.dismiss();
            });
        });
        detail.show();
    }

    private static void cleanup(State state) {
        state.closed = true;
        RareCandy.removeListener(state.listener);
        state.handler.removeCallbacksAndMessages(null);
        // Do not cancel the process-wide client: the farm continues refreshing with this dialog closed.
    }

    private static void toast(Activity activity, String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}
