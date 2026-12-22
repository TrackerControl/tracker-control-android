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

import android.content.Intent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat;
import androidx.recyclerview.widget.RecyclerView;

import net.kollnig.missioncontrol.R;

/** The single row above the apps: the default blocking mode and what the rule icon means. */
class AppsHeaderAdapter extends RecyclerView.Adapter<AppsHeaderAdapter.ViewHolder> {
    @StringRes
    private int mode = R.string.blocking_mode_minimal;
    private boolean enabled = true;

    void setMode(@StringRes int mode) {
        if (this.mode != mode) {
            this.mode = mode;
            notifyItemChanged(0);
        }
    }

    void setEnabled(boolean enabled) {
        if (this.enabled != enabled) {
            this.enabled = enabled;
            notifyItemChanged(0);
        }
    }

    @Override
    public int getItemCount() {
        return 1;
    }

    @NonNull
    @Override
    public ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        ViewHolder holder = new ViewHolder(LayoutInflater.from(parent.getContext())
                .inflate(R.layout.apps_header, parent, false));
        if (Util.isPlayStoreInstall(parent.getContext())) {
            // The Play Store build only offers Minimal, so there is nothing to change.
            holder.mode.setCompoundDrawablesRelative(null, null, null, null);
            holder.mode.setBackground(null);
        } else {
            holder.mode.setOnClickListener(v -> v.getContext().startActivity(
                    new Intent(v.getContext(), ActivitySettings.class)
                            .putExtra(ActivitySettings.EXTRA_CHOOSE_BLOCKING_MODE, true)));
            ViewCompat.replaceAccessibilityAction(holder.mode, AccessibilityActionCompat.ACTION_CLICK,
                    parent.getContext().getString(R.string.apps_change_default_mode), null);
        }
        return holder;
    }

    @Override
    public void onBindViewHolder(@NonNull ViewHolder holder, int position) {
        holder.mode.setText(holder.mode.getContext().getString(R.string.apps_default_mode,
                holder.mode.getContext().getString(mode)));
        holder.disabled.setVisibility(enabled ? View.GONE : View.VISIBLE);
    }

    static class ViewHolder extends RecyclerView.ViewHolder {
        final TextView mode;
        final TextView disabled;

        ViewHolder(View itemView) {
            super(itemView);
            mode = itemView.findViewById(R.id.app_default_mode);
            disabled = itemView.findViewById(R.id.tvDisabled);
        }
    }
}
