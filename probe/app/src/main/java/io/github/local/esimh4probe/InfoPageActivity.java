package io.github.local.esimh4probe;

import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import io.github.local.esimh4ui.RefreshScrollView;
import io.github.local.esimh4ui.Scaffold;
import io.github.local.esimh4ui.ThemedActivity;
import io.github.local.esimh4ui.UiKit;
import java.util.ArrayList;
import java.util.List;

/**
 * A secondary page made of titled cards with label / value lines, notes and buttons. A subclass
 * supplies {@link #load}; pull down, or come back to the page, to read again. The Miuix style
 * shows the Compose page ({@code InfoPageScreen.kt}), the Material 3 style the View page below.
 */
public abstract class InfoPageActivity extends ThemedActivity {
    /** Reading is often instant; keep the pull indicator visible this long so the pull registers. */
    private static final long MIN_REFRESH_MS = 400L;

    /** One label / value line. */
    public static final class Line {
        final String label;
        final String value;
        /** Null for plain values; otherwise green (true) or red (false). */
        final Boolean ok;
        /** Monospace value (versions, IDs). */
        final boolean mono;

        Line(String label, String value, Boolean ok, boolean mono) {
            this.label = label;
            this.value = value;
            this.ok = ok;
            this.mono = mono;
        }
    }

    /** A button at the end of a card; {@link #onClick} runs on the UI thread. */
    public static final class Action {
        final String label;
        final Runnable onClick;

        Action(String label, Runnable onClick) {
            this.label = label;
            this.onClick = onClick;
        }
    }

    /** A titled card: an optional note, then lines, then buttons. */
    public static final class Section {
        final String title;
        String note;
        final List<Line> lines = new ArrayList<>();
        final List<Action> actions = new ArrayList<>();

        Section(String title) {
            this.title = title;
        }

        Section note(String text) {
            note = text;
            return this;
        }

        Section line(String label, String value, Boolean ok, boolean mono) {
            lines.add(new Line(label, value, ok, mono));
            return this;
        }

        Section action(String label, Runnable onClick) {
            actions.add(new Action(label, onClick));
            return this;
        }
    }

    /** Miuix style: what the Compose page shows; null in the Material 3 style. */
    private InfoPageState composeState;
    private Scaffold scaffold;
    private RefreshScrollView page;
    private LinearLayout content;
    private boolean loading;
    private boolean loadAgain;

    abstract String pageTitle();

    /** Reads the page. Runs on a worker thread. */
    abstract List<Section> load();

    /** The theme colors, for the Compose page (the field is protected). */
    UiKit.Palette paletteColors() {
        return palette;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (UiKit.isMiuix()) {
            composeState = new InfoPageState();
            UiKit.applyEdgeToEdge(this, palette);
            InfoPageScreen.setInfoPageContent(this, composeState);
            return;
        }
        String title = pageTitle();
        scaffold = new Scaffold(this, palette, title, null, true);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        addNote(content, getString(R.string.info_reading), 18);
        page = scaffold.addPage(content, io.github.local.esimh4ui.R.id.ui_page_1, title);
        page.setOnRefreshListener(() -> refresh(true));
        setContentView(scaffold.root);
        UiKit.applyEdgeToEdge(this, palette);
        // onResume reads the values.
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!isThemeRecreating()) refresh(false);
    }

    @Override
    protected void onDestroy() {
        if (scaffold != null) scaffold.release();
        super.onDestroy();
    }

    /** Reads the page again; {@code pulled} shows the pull-to-refresh indicator meanwhile. */
    void refresh(boolean pulled) {
        if (pulled) setRefreshing(true);
        if (loading) {
            loadAgain = true;
            return;
        }
        loading = true;
        long started = SystemClock.elapsedRealtime();
        new Thread(() -> {
            List<Section> sections = null;
            try {
                sections = load();
            } catch (Throwable t) {
                Log.w("EsimH4Probe", "could not read the page", t);
            }
            List<Section> result = sections;
            runOnUiThread(() -> {
                loading = false;
                if (isFinishing() || isDestroyed()) return;
                if (result != null) show(result);
                if (loadAgain) {
                    loadAgain = false;
                    refresh(false);
                    return;
                }
                long left = MIN_REFRESH_MS - (SystemClock.elapsedRealtime() - started);
                getWindow().getDecorView().postDelayed(() -> {
                    if (!loading) setRefreshing(false);
                }, Math.max(0L, left));
            });
        }, "EsimH4-InfoPage").start();
    }

    /** Runs {@code work} off the UI thread, for the actions of a page. */
    static void runInBackground(Runnable work) {
        new Thread(work, "EsimH4-InfoAction").start();
    }

    void toast(int text) {
        Toast.makeText(getApplicationContext(), text, Toast.LENGTH_LONG).show();
    }

    private void setRefreshing(boolean refreshing) {
        if (composeState != null) composeState.setRefreshing(refreshing);
        if (page != null) page.setRefreshing(refreshing);
    }

    private void show(List<Section> sections) {
        if (composeState != null) {
            composeState.setSections(sections);
            return;
        }
        content.removeAllViews();
        for (Section section : sections) {
            content.addView(UiKit.createSectionHeader(this, palette, section.title));
            LinearLayout card = UiKit.createCard(this, palette);
            if (section.note != null) addNote(card, section.note, 0);
            for (Line line : section.lines) {
                TextView value = UiKit.addInfoLine(this, palette, card, line.label, line.value, line.mono);
                if (line.ok != null && !line.ok) value.setTextColor(palette.error);
            }
            for (Action action : section.actions) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (card.getChildCount() > 0) lp.topMargin = UiKit.dp(this, 12);
                card.addView(UiKit.createActionButton(
                        this, palette, UiKit.ButtonStyle.TONAL, 0, action.label, 44, action.onClick), lp);
            }
            content.addView(card);
        }
    }

    private void addNote(LinearLayout parent, String text, int topMarginDp) {
        TextView note = new TextView(this);
        note.setText(text);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        note.setLineSpacing(UiKit.dpf(this, 2.5f), 1.0f);
        note.setTextColor(palette.onSurfaceVariant);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = UiKit.dp(this, topMarginDp);
        parent.addView(note, lp);
    }
}
