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

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Rare Candy quest list dialog. Shows a feature toggle and a scrollable list of Rare Candy
 * field research quests fetched from nycpokemap.com. Auto-refreshes every 60 seconds while
 * the dialog is open and the feature is enabled.
 *
 * <p>Networking runs on a single background {@link ExecutorService}; parsing happens off
 * the main thread inside the client. A request generation counter rejects any response that
 * arrives after the dialog closes or the feature is toggled off, so stale data never lands.
 * All timers, the client and the executor are torn down on dismiss via {@link DialogLifecycle}.
 */
public final class RareCandyDialog {
    private RareCandyDialog() {}

    private static final long REFRESH_MS = RareCandyData.REFRESH_SECONDS * 1000L;

    /** Entry point wired by the settings panel or automation hub. */
    public static void show(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        Context ui = Theme.wrap(activity);

        State state = new State();
        state.activity = activity;

        LinearLayout body = new LinearLayout(ui);
        body.setOrientation(LinearLayout.VERTICAL);
        int pad = Theme.dp(ui, 16);
        body.setPadding(pad, pad, pad, pad);

        // Feature toggle
        state.toggle = new CheckBox(ui);
        state.toggle.setText("Enable Rare Candy farm");
        state.toggle.setChecked(RareCandy.enabled());
        body.addView(state.toggle);

        TextView help = new TextView(ui);
        help.setText("Fetches Rare Candy quests from nycpokemap.com and refreshes every 60 seconds.\n"
            + "Tap a quest to walk or teleport to that PokéStop.");
        help.setTextSize(12);
        help.setTextColor(Theme.muted());
        help.setPadding(0, 0, 0, Theme.dp(ui, 12));
        body.addView(help);

        // Status line
        state.status = new TextView(ui);
        state.status.setTextSize(12);
        state.status.setTextColor(Theme.muted());
        state.status.setPadding(0, 0, 0, Theme.dp(ui, 8));
        body.addView(state.status);

        // Quest list container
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

        // Toggle handler
        state.toggle.setOnCheckedChangeListener((button, on) -> {
            RareCandy.setEnabled(on);
            if (on) {
                state.epoch++;
                fetchNow(state);
            } else {
                state.epoch++;
                state.snapshot = null;
                rebuildList(state);
            }
        });

        dialog.setOnShowListener(d -> {
            Theme.style(body);
            Theme.chrome(dialog);
            Theme.card(dialog);
            startPolling(state);
            if (RareCandy.enabled()) fetchNow(state);
        });

        DialogLifecycle.bind(activity, dialog, () -> cleanup(state));

        dialog.show();
    }

    /** Mutable dialog state; avoids closure issues with lambda captures. */
    private static final class State {
        Activity activity;
        AlertDialog dialog;
        CheckBox toggle;
        TextView status;
        LinearLayout questList;
        RareCandyClient client = new RareCandyClient();
        Handler handler = new Handler(Looper.getMainLooper());
        ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
            Thread t = new Thread(task, "rare-candy-fetch");
            t.setDaemon(true);
            return t;
        });
        long epoch;
        volatile RareCandyData.Snapshot snapshot;
        volatile boolean closed;
    }

    private static void startPolling(State state) {
        Runnable poll = new Runnable() {
            @Override public void run() {
                if (state.closed || !state.dialog.isShowing()) return;
                if (RareCandy.enabled()) fetchNow(state);
                state.handler.postDelayed(this, REFRESH_MS);
            }
        };
        state.handler.post(poll);
    }

    private static void fetchNow(State state) {
        if (state.closed || !RareCandy.enabled()) return;
        long fetchEpoch = ++state.epoch;
        state.status.setText("Loading quests...");
        state.status.setTextColor(Theme.muted());
        state.executor.execute(() -> {
            try {
                RareCandyData.Snapshot result = state.client.fetch();
                if (state.closed || fetchEpoch != state.epoch) return;
                state.snapshot = result;
                state.handler.post(() -> {
                    if (!state.closed && state.dialog.isShowing()) rebuildList(state);
                });
            } catch (RareCandyClient.QuestException qe) {
                if (state.closed || fetchEpoch != state.epoch) return;
                state.handler.post(() -> {
                    if (state.closed || !state.dialog.isShowing()) return;
                    state.status.setText("Could not load quests: " + qe.getMessage());
                    state.status.setTextColor(Theme.muted());
                });
            } catch (Exception e) {
                if (state.closed || fetchEpoch != state.epoch) return;
                state.handler.post(() -> {
                    if (state.closed || !state.dialog.isShowing()) return;
                    state.status.setText("Could not load quests. Retrying in 60 s.");
                    state.status.setTextColor(Theme.muted());
                });
            }
        });
    }

    private static void rebuildList(State state) {
        Context ui = state.questList.getContext();
        state.questList.removeAllViews();

        if (!RareCandy.enabled()) {
            state.status.setText("Rare Candy farm is off.");
            state.status.setTextColor(Theme.muted());
            return;
        }

        RareCandyData.Snapshot snap = state.snapshot;
        if (snap == null) {
            state.status.setText("Loading quests...");
            state.status.setTextColor(Theme.muted());
            return;
        }

        if (snap.entries.isEmpty()) {
            state.status.setText("No Rare Candy quests available right now.");
            state.status.setTextColor(Theme.muted());
            return;
        }

        long now = System.currentTimeMillis();
        long ageSec = (now - snap.fetchedAt) / 1000;
        String ageText = ageSec < 60 ? ageSec + "s ago" : (ageSec / 60) + "m ago";
        state.status.setText(snap.entries.size() + " quest" + (snap.entries.size() != 1 ? "s" : "")
            + " · Updated " + ageText);
        state.status.setTextColor(Theme.muted());

        double currentLat = Control.currentLatitude();
        double currentLon = Control.currentLongitude();
        boolean hasLocation = Double.isFinite(currentLat) && Double.isFinite(currentLon);

        for (RareCandyData.Entry entry : snap.entries) {
            addQuestRow(ui, state, entry, currentLat, currentLon, hasLocation);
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

        // Left: candy icon label (×N)
        TextView candyBadge = new TextView(ui);
        candyBadge.setText("×" + entry.candyAmount);
        candyBadge.setTextSize(16);
        candyBadge.setTypeface(Theme.medium());
        candyBadge.setTextColor(Theme.accent());
        candyBadge.setGravity(Gravity.CENTER);
        candyBadge.setMinimumWidth(Theme.dp(ui, 40));
        row.addView(candyBadge);

        // Center: the task is the primary instruction; the stop and distance are secondary details.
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
            double distKm = RareCandyData.distanceKm(currentLat, currentLon, entry.lat, entry.lng);
            TextView distView = new TextView(ui);
            distView.setText(RareCandyData.formatDistance(distKm));
            distView.setTextSize(11);
            distView.setTextColor(Theme.accent());
            distView.setPadding(0, Theme.dp(ui, 2), 0, 0);
            texts.addView(distView);
        }

        row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        // Style the row
        row.setBackground(SettingsUi.ripple(SettingsUi.cardBackground(ui)));

        // Tap handler: walk / teleport / copy coords
        row.setOnClickListener(v -> showQuestActions(state, entry));

        // Keep separate cards visually distinct instead of letting adjacent rows touch.
        LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowParams.bottomMargin = Theme.dp(ui, Theme.SPACE_3);
        state.questList.addView(row, rowParams);
    }

    private static String taskText(RareCandyData.Entry entry) {
        return entry.task.isEmpty() ? "Task details unavailable" : entry.task;
    }

    private static void showQuestActions(State state, RareCandyData.Entry entry) {
        Activity activity = state.activity;
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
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
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        body.addView(title);

        TextView rewardLine = new TextView(ui);
        rewardLine.setText(entry.rewardText);
        rewardLine.setTextSize(13);
        body.addView(rewardLine);

        double currentLat = Control.currentLatitude();
        double currentLon = Control.currentLongitude();
        if (Double.isFinite(currentLat) && Double.isFinite(currentLon)) {
            double distKm = RareCandyData.distanceKm(currentLat, currentLon, entry.lat, entry.lng);
            TextView distLine = new TextView(ui);
            distLine.setText(RareCandyData.formatDistance(distKm) + " away");
            distLine.setTextSize(12);
            distLine.setTextColor(Theme.accent());
            distLine.setPadding(0, Theme.dp(ui, 4), 0, Theme.dp(ui, 8));
            body.addView(distLine);
        }

        // Action buttons
        LinearLayout actions = new LinearLayout(ui);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, Theme.dp(ui, 12), 0, 0);

        Button walk = new Button(ui);
        walk.setText("Walk");
        walk.setAllCaps(false);

        Button teleport = new Button(ui);
        teleport.setText("Teleport");
        teleport.setAllCaps(false);

        Button copyCoords = new Button(ui);
        copyCoords.setText("Copy coords");
        copyCoords.setAllCaps(false);

        actions.addView(walk, new LinearLayout.LayoutParams(0, Theme.dp(ui, 48), 1f));
        actions.addView(teleport, new LinearLayout.LayoutParams(0, Theme.dp(ui, 48), 1f));
        actions.addView(copyCoords, new LinearLayout.LayoutParams(0, Theme.dp(ui, 48), 1f));
        body.addView(actions);

        AlertDialog[] detailHolder = new AlertDialog[1];
        AlertDialog detail = Theme.builder(ui)
            .setTitle("Quest")
            .setView(body)
            .setNegativeButton("Close", null)
            .create();
        detailHolder[0] = detail;

        detail.setOnShowListener(d -> {
            Theme.style(body);
            // Theme.style recolours the whole tree; restore the quest hierarchy afterwards.
            taskLine.setTextColor(Theme.ink());
            title.setTextColor(Theme.muted());
            Theme.chrome(detail);

            walk.setOnClickListener(v -> {
                if (!Control.canEnable()) {
                    toast(activity, "Location adapter is not ready.");
                    return;
                }
                if (activity.isFinishing() || activity.isDestroyed()) return;
                Control.walkTo(entry.lat, entry.lng);
                toast(activity, "Walking to " + (entry.stopName.isEmpty() ? "the PokéStop" : entry.stopName) + ".");
                detail.dismiss();
                state.dialog.dismiss();
            });

            teleport.setOnClickListener(v -> {
                if (!Control.canEnable()) {
                    toast(activity, "Location adapter is not ready.");
                    return;
                }
                if (activity.isFinishing() || activity.isDestroyed()) return;
                TeleportDialog.confirm(activity, entry.lat, entry.lng, (lat, lon) -> {
                    Control.teleport(lat, lon);
                    toast(activity, "Teleported to " + (entry.stopName.isEmpty() ? "the PokéStop" : entry.stopName) + ".");
                    return true;
                });
            });

            copyCoords.setOnClickListener(v -> {
                CoordinateClipboard.copy(activity, entry.lat, entry.lng, "Coordinates copied.");
                toast(activity, CoordinateClipboard.text(entry.lat, entry.lng));
                detail.dismiss();
            });
        });

        detail.show();
    }

    private static void cleanup(State state) {
        state.closed = true;
        state.handler.removeCallbacksAndMessages(null);
        state.client.cancel();
        state.executor.shutdownNow();
    }

    private static void toast(Activity activity, String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}
