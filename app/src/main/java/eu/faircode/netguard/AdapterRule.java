/*
 * This file is from NetGuard.
 *
 * NetGuard is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * NetGuard is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with NetGuard.  If not, see <http://www.gnu.org/licenses/>.
 *
 * Copyright © 2015–2020 Marcel Bokhorst (M66B)
 * Copyright © 2019–2026 Konrad Kollnig
 */

package eu.faircode.netguard;

import static net.kollnig.missioncontrol.DetailsActivity.INTENT_EXTRA_APP_NAME;
import static net.kollnig.missioncontrol.DetailsActivity.INTENT_EXTRA_APP_PACKAGENAME;
import static net.kollnig.missioncontrol.DetailsActivity.INTENT_EXTRA_APP_UID;
import static eu.faircode.netguard.ActivityMain.REQUEST_DETAILS_UPDATED;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.TypedArray;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.net.Uri;
import android.util.Log;
import android.util.TypedValue;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Filter;
import android.widget.Filterable;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.load.DecodeFormat;
import com.bumptech.glide.request.RequestOptions;
import com.google.android.material.snackbar.Snackbar;

import net.kollnig.missioncontrol.Common;
import net.kollnig.missioncontrol.DetailsActivity;
import net.kollnig.missioncontrol.R;
import net.kollnig.missioncontrol.data.AppProtectionState;
import net.kollnig.missioncontrol.data.BlockingMode;
import net.kollnig.missioncontrol.data.PausedApps;
import net.kollnig.missioncontrol.data.TrackerBlocklist;
import net.kollnig.missioncontrol.data.InternetBlocklist;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class AdapterRule extends RecyclerView.Adapter<AdapterRule.ViewHolder> implements Filterable {
    private static final String TAG = "TrackerControl.Adapter";

    private View anchor;
    private LayoutInflater inflater;
    private RecyclerView rv;
    private int colorText;
    private int colorOn;
    private int colorOff;
    private int colorGrayed;
    private boolean wifiActive = true;
    private boolean otherActive = true;
    private boolean live = true;
    private final Context appContext;
    private List<Rule> listAll = new ArrayList<>();
    private List<Rule> listFiltered = new ArrayList<>();
    // Full installed-app set used only for search, so apps hidden from the visible
    // list by the display filters remain reachable (#420, #483). Built lazily and
    // invalidated whenever the visible list is replaced.
    private List<Rule> searchPool = null;
    private int iconSize;
    private final RequestOptions glideOptions;
    private String cachedSort;

    private static final ColorMatrixColorFilter GREYSCALE_FILTER;
    static {
        ColorMatrix matrix = new ColorMatrix();
        matrix.setSaturation(0);
        GREYSCALE_FILTER = new ColorMatrixColorFilter(matrix);
    }

    public static class ViewHolder extends RecyclerView.ViewHolder {
        public final ImageView ivIcon;
        public final TextView tvName;
        public final ImageView ivException;
        public final TextView tvDetails;

        public ViewHolder(View itemView) {
            super(itemView);
            ivIcon = itemView.findViewById(R.id.ivIcon);
            tvName = itemView.findViewById(R.id.tvName);
            ivException = itemView.findViewById(R.id.app_exception);
            tvDetails = itemView.findViewById(R.id.app_details);
        }
    }

    public AdapterRule(Context context, View anchor) {
        this.anchor = anchor;
        this.appContext = context.getApplicationContext();
        this.inflater = LayoutInflater.from(context);
        this.glideOptions = new RequestOptions().format(DecodeFormat.PREFER_RGB_565);

        TypedArray ta = context.getTheme().obtainStyledAttributes(new int[] { android.R.attr.textColorPrimary });
        try {
            colorText = ta.getColor(0, 0);
        } finally {
            ta.recycle();
        }

        TypedValue tv = new TypedValue();
        context.getTheme().resolveAttribute(R.attr.colorOn, tv, true);
        colorOn = tv.data;
        context.getTheme().resolveAttribute(R.attr.colorOff, tv, true);
        colorOff = tv.data;

        colorGrayed = ContextCompat.getColor(context, R.color.colorGrayed);

        TypedValue typedValue = new TypedValue();
        context.getTheme().resolveAttribute(android.R.attr.listPreferredItemHeight, typedValue, true);
        this.iconSize = TypedValue.complexToDimensionPixelSize(typedValue.data,
                context.getResources().getDisplayMetrics());

        this.cachedSort = PreferenceManager.getDefaultSharedPreferences(context)
                .getString("sort", "trackers_week");

        setHasStableIds(true);
    }

    public void updateSortPreference(String sort) {
        this.cachedSort = sort;
    }

    public void set(List<Rule> listRule) {
        listAll = listRule;
        searchPool = null; // rebuilt lazily on next search
        List<Rule> oldList = listFiltered;
        listFiltered = new ArrayList<>(listRule);
        DiffUtil.DiffResult result = DiffUtil.calculateDiff(new RuleDiffCallback(oldList, listFiltered));
        result.dispatchUpdatesTo(this);
    }

    private static class RuleDiffCallback extends DiffUtil.Callback {
        private final List<Rule> oldList;
        private final List<Rule> newList;

        RuleDiffCallback(List<Rule> oldList, List<Rule> newList) {
            this.oldList = oldList;
            this.newList = newList;
        }

        @Override
        public int getOldListSize() {
            return oldList.size();
        }

        @Override
        public int getNewListSize() {
            return newList.size();
        }

        @Override
        public boolean areItemsTheSame(int oldItemPosition, int newItemPosition) {
            Rule oldRule = oldList.get(oldItemPosition);
            Rule newRule = newList.get(newItemPosition);
            return oldRule.uid == newRule.uid && oldRule.packageName.equals(newRule.packageName);
        }

        @Override
        public boolean areContentsTheSame(int oldItemPosition, int newItemPosition) {
            Rule oldRule = oldList.get(oldItemPosition);
            Rule newRule = newList.get(newItemPosition);
            return oldRule.uid == newRule.uid
                    && oldRule.packageName.equals(newRule.packageName)
                    && oldRule.expanded == newRule.expanded
                    && oldRule.changed == newRule.changed
                    && oldRule.apply == newRule.apply
                    && oldRule.tracker_protect == newRule.tracker_protect
                    && oldRule.hosts == newRule.hosts;
        }
    }

    // Network-state changes recompute every visible row; no exact range exists.
    @SuppressLint("NotifyDataSetChanged")
    public void setWifiActive() {
        wifiActive = true;
        otherActive = false;
        notifyDataSetChanged();
    }

    // Network-state changes recompute every visible row; no exact range exists.
    @SuppressLint("NotifyDataSetChanged")
    public void setMobileActive() {
        wifiActive = false;
        otherActive = true;
        notifyDataSetChanged();
    }

    // Network-state changes recompute every visible row; no exact range exists.
    @SuppressLint("NotifyDataSetChanged")
    public void setDisconnected() {
        wifiActive = false;
        otherActive = false;
        notifyDataSetChanged();
    }

    public boolean isLive() {
        return this.live;
    }

    @Override
    public void onAttachedToRecyclerView(RecyclerView recyclerView) {
        super.onAttachedToRecyclerView(recyclerView);
        rv = recyclerView;
    }

    @Override
    public void onDetachedFromRecyclerView(RecyclerView recyclerView) {
        super.onDetachedFromRecyclerView(recyclerView);
        rv = null;
    }

    /**
     * The details screen and pauses write these preferences without rebuilding
     * the list, so a rebind must not rely on the values the rule was loaded with.
     */
    private static void refreshProtection(Context context, Rule rule) {
        rule.apply = context.getSharedPreferences("apply", Context.MODE_PRIVATE)
                .getBoolean(rule.packageName, true);
        rule.tracker_protect = BlockingMode.isTrackerProtectionEnabled(context,
                context.getSharedPreferences("tracker_protect", Context.MODE_PRIVATE), rule.packageName);
    }

    private static int exceptionLabel(Context context, Rule rule, AppProtectionState state) {
        if (!rule.internet)
            return 0;
        switch (state) {
            case BYPASSED:
                return PausedApps.isPaused(context, rule.packageName)
                        ? R.string.app_protection_paused : R.string.app_bypasses_trackercontrol;
            case NO_INTERNET:
                return R.string.internet_blocked;
            case TRACKERS_ALLOWED:
                return R.string.app_state_trackers_allowed;
            case MINIMAL_ONLY:
                return R.string.app_state_essential_only;
            default:
                // Minimal mode ignores per-company and category overrides.
                if (BlockingMode.isMinimalMode(context))
                    return 0;
                return TrackerBlocklist.getInstance(context).hasCustomRules(rule.uid, BlockingMode.isStrictMode(context))
                        ? R.string.app_custom_tracker_rules : 0;
        }
    }

    private static void bindException(ViewHolder holder, Rule rule, AppProtectionState state) {
        ImageView icon = holder.ivException;
        Context context = icon.getContext();
        int label = exceptionLabel(context, rule, state);
        icon.setVisibility(label == 0 ? View.GONE : View.VISIBLE);
        if (label == 0) {
            icon.setOnClickListener(null);
            icon.setContentDescription(null);
            return;
        }
        String explanation = context.getString(R.string.app_exception_description, rule.name, context.getString(label));
        icon.setContentDescription(explanation);
        icon.setOnClickListener(v -> Snackbar.make(v, explanation, Snackbar.LENGTH_LONG)
                .setAnchorView(R.id.bottomNav).show());
    }

    @Override
    public void onBindViewHolder(final ViewHolder holder, int position) {
        final Context context = holder.itemView.getContext();

        // Get rule
        final Rule rule = listFiltered.get(position);
        refreshProtection(context, rule);
        final InternetBlocklist internetBlocklist = InternetBlocklist.getInstance(context);
        final boolean blockedInternet = internetBlocklist.blockedInternet(rule.uid);
        final SharedPreferences minimalOnlyPrefs =
                context.getSharedPreferences("tracker_essential", Context.MODE_PRIVATE);
        boolean minimalOnly = BlockingMode.isMinimalOnlyApp(context, minimalOnlyPrefs, rule.packageName);
        final AppProtectionState state = AppProtectionState.resolve(
                rule.apply, rule.tracker_protect, blockedInternet, minimalOnly);
        bindException(holder, rule, state);
        // The Internet toggle below is available for every app TrackerControl
        // still sees. Reading it off the shared state model keeps the main list
        // and the details screen in agreement — in particular, an app with its
        // tracker protection turned off can still have its Internet blocked,
        // which the old apply && tracker_protect test denied outside Minimal.
        final boolean active = state != AppProtectionState.BYPASSED;

        // Show application icon
        if (rule.icon <= 0)
            holder.ivIcon.setImageResource(android.R.drawable.sym_def_app_icon);
        else {
            Uri uri = Uri.parse("android.resource://" + rule.packageName + "/" + rule.icon);
            GlideApp.with(context)
                    .applyDefaultRequestOptions(glideOptions)
                    .load(uri)
                    .override(iconSize, iconSize)
                    .into(holder.ivIcon);
        }

        // Show application label
        holder.tvName.setText(rule.name);

        // Show application state
        holder.tvName.setTextColor(rule.system ? colorOff : colorText);

        // Show if Internet access blocked
        final ImageView iv = holder.ivIcon;
        setGreyscale(iv, rule.internet && active && blockedInternet);
        updateToggleContentDescription(iv, context, rule, active, blockedInternet);
        holder.ivIcon.setOnClickListener(view -> {
            if (!rule.internet)
                return;

            if (!active) {
                Snackbar s = Common.getSnackbar((Activity) context, R.string.bypass_vpn_error);
                if (s != null)
                    s.show();
                return;
            }

            boolean wasBlocked = internetBlocklist.blockedInternet(rule.uid);
            if (wasBlocked) {
                internetBlocklist.unblock(context, rule.uid);
                Toast.makeText(context, R.string.internet_unblocked, Toast.LENGTH_SHORT).show();
            } else {
                internetBlocklist.block(context, rule.uid);
                Toast.makeText(context, R.string.internet_blocked, Toast.LENGTH_SHORT).show();
            }
            bindException(holder, rule, AppProtectionState.resolve(
                    rule.apply, rule.tracker_protect, !wasBlocked, minimalOnly));
            setGreyscale(iv, !wasBlocked);
            updateToggleContentDescription(iv, context, rule, true, !wasBlocked);
        });

        boolean pastWeekOnly = !("trackers_all".equals(cachedSort));
        final int trackerCount = rule.getTrackerCount(pastWeekOnly);
        if (trackerCount > 0) {
            holder.tvDetails.setVisibility(View.VISIBLE);
            if (pastWeekOnly)
                holder.tvDetails.setText(context.getResources().getQuantityString(
                        R.plurals.n_companies_found_week, trackerCount, trackerCount));
            else
                holder.tvDetails.setText(context.getResources().getQuantityString(
                        R.plurals.n_companies_found, trackerCount, trackerCount));
        } else if (!rule.internet) {
            holder.tvDetails.setVisibility(View.VISIBLE);
            holder.tvDetails.setText(R.string.no_internet);
        } else
            holder.tvDetails.setVisibility(View.GONE);

        holder.itemView.setOnClickListener(view -> {
            if (!rule.internet) {
                Snackbar s = Common.getSnackbar((Activity) context, R.string.no_internet_message);
                if (s != null)
                    s.show();
            } else {
                final Intent settings = new Intent(context, DetailsActivity.class);
                settings.putExtra(INTENT_EXTRA_APP_NAME, rule.name);
                settings.putExtra(INTENT_EXTRA_APP_PACKAGENAME, rule.packageName);
                settings.putExtra(INTENT_EXTRA_APP_UID, rule.uid);
                ((Activity) context).startActivityForResult(settings, REQUEST_DETAILS_UPDATED);
            }
        });

        // NOTE: Views inside the legacy GONE LinearLayout in rule.xml (llApplication,
        // ivExpander, tvHosts, rlLockdown, llConfiguration, lvAccess, ivLive,
        // btnLogging, cbNotify, btnClearAccess, etc.) are never visible.
        // All binding work for those views has been removed to improve scroll performance.
        // The legacy expanded-state code (database queries, AdapterAccess creation,
        // click listeners on hidden views) was the primary cause of scroll jank.
    }

    /**
     * Sets a screen-reader-friendly content description on the app icon /
     * Internet toggle button, reflecting the app's name and current
     * block/allow state (accessibility fix for #231).
     */
    private void updateToggleContentDescription(ImageView iv, Context context, Rule rule,
            boolean active, boolean blocked) {
        final String description;
        if (!rule.internet)
            description = context.getString(R.string.toggle_no_internet_description, rule.name);
        else if (!active)
            description = context.getString(R.string.toggle_internet_unavailable_description,
                    rule.name);
        else if (blocked)
            description = context.getString(R.string.toggle_allow_internet_description, rule.name);
        else
            description = context.getString(R.string.toggle_block_internet_description, rule.name);
        iv.setContentDescription(description);
    }

    private void setGreyscale(ImageView iv, boolean on) {
        if (on) {
            iv.setColorFilter(GREYSCALE_FILTER);
            iv.setImageAlpha(128);
        } else {
            iv.setColorFilter(null);
            iv.setImageAlpha(255);
        }
    }

    @Override
    public void onViewRecycled(ViewHolder holder) {
        super.onViewRecycled(holder);
    }

    // A root rule updates its UID-related rows recursively, so the exact range
    // is not known when the complete presentation is refreshed.
    @SuppressLint("NotifyDataSetChanged")
    private void updateRule(Context context, Rule rule, boolean root, List<Rule> listAll) {
        SharedPreferences apply = context.getSharedPreferences("apply", Context.MODE_PRIVATE);
        SharedPreferences tracker_protect = context.getSharedPreferences("tracker_protect", Context.MODE_PRIVATE);
        SharedPreferences notify = context.getSharedPreferences("notify", Context.MODE_PRIVATE);

        apply.edit().putBoolean(rule.packageName, rule.apply).apply();
        // Only a re-included app leaves the mode-managed exclusion set; clearing
        // it on exclusion would make a Minimal-mode auto-exclusion permanent.
        if (rule.apply)
            BlockingMode.clearAutoExcludedApp(context, rule.packageName);
        tracker_protect.edit().putBoolean(rule.packageName, rule.tracker_protect).apply();

        if (rule.notify)
            notify.edit().remove(rule.packageName).apply();
        else
            notify.edit().putBoolean(rule.packageName, rule.notify).apply();

        rule.updateChanged(context);
        Log.i(TAG, "Updated " + rule);

        List<Rule> listModified = new ArrayList<>();
        for (String pkg : rule.related) {
            for (Rule related : listAll)
                if (related.packageName.equals(pkg)) {
                    related.apply = rule.apply;
                    related.tracker_protect = rule.tracker_protect;
                    related.notify = rule.notify;
                    listModified.add(related);
                }
        }

        List<Rule> listSearch = (root ? new ArrayList<>(listAll) : listAll);
        listSearch.remove(rule);
        for (Rule modified : listModified)
            listSearch.remove(modified);
        for (Rule modified : listModified)
            updateRule(context, modified, false, listSearch);

        if (root) {
            notifyDataSetChanged();
            NotificationManagerCompat.from(context).cancel(rule.uid);
            ServiceSinkhole.reload("rule changed", context, false);
        }
    }

    /**
     * The set searched by the search box. It is the visible list plus every other installed
     * app, so apps hidden by the display filters (system / frozen / no-internet) but still
     * routed and filtered by TC can be found and configured (#420, #483). Visible apps keep
     * their fully-populated rules (with tracker counts); hidden apps are added as lightweight
     * stubs. Built once per visible-list update and cached.
     */
    private synchronized List<Rule> getSearchPool() {
        if (searchPool != null)
            return searchPool;

        List<Rule> pool = new ArrayList<>(listAll);
        Set<String> present = new HashSet<>();
        for (Rule rule : listAll)
            present.add(rule.packageName);
        try {
            for (Rule stub : Rule.getSearchStubs(appContext))
                if (!present.contains(stub.packageName))
                    pool.add(stub);
        } catch (Throwable ex) {
            Log.e(TAG, ex.toString() + "\n" + Log.getStackTraceString(ex));
        }

        searchPool = pool;
        return pool;
    }

    @Override
    public Filter getFilter() {
        return new Filter() {
            @Override
            protected FilterResults performFiltering(CharSequence query) {
                List<Rule> listResult = new ArrayList<>();
                String queryStr = query == null ? "" : query.toString().toLowerCase(Locale.ROOT).trim();
                if (queryStr.isEmpty())
                    listResult.addAll(listAll);
                else {
                    int uid;
                    try {
                        uid = Integer.parseInt(queryStr);
                    } catch (NumberFormatException ignore) {
                        uid = -1;
                    }
                    // Search the full installed-app set, not just the visible list, so hidden
                    // but filtered apps stay reachable (#420, #483).
                    for (Rule rule : getSearchPool())
                        if (rule.uid == uid ||
                                rule.packageName.toLowerCase(Locale.ROOT).contains(queryStr) ||
                                (rule.name != null && rule.name.toLowerCase(Locale.ROOT).contains(queryStr)))
                            listResult.add(rule);
                }

                FilterResults result = new FilterResults();
                result.values = listResult;
                result.count = listResult.size();
                return result;
            }

            @Override
            protected void publishResults(CharSequence query, FilterResults result) {
                List<Rule> oldList = listFiltered;
                List<Rule> newFiltered = new ArrayList<>();
                if (result == null)
                    newFiltered.addAll(listAll);
                else {
                    newFiltered.addAll((List<Rule>) result.values);
                    if (newFiltered.size() == 1)
                        newFiltered.get(0).expanded = true;
                }
                listFiltered = newFiltered;
                DiffUtil.DiffResult diffResult = DiffUtil.calculateDiff(new RuleDiffCallback(oldList, listFiltered));
                diffResult.dispatchUpdatesTo(AdapterRule.this);
            }
        };
    }

    @Override
    public AdapterRule.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
        return new ViewHolder(inflater.inflate(R.layout.rule, parent, false));
    }

    @Override
    public long getItemId(int position) {
        Rule rule = listFiltered.get(position);
        return rule.packageName.hashCode() * 100000L + rule.uid;
    }

    @Override
    public int getItemCount() {
        return listFiltered.size();
    }
}
