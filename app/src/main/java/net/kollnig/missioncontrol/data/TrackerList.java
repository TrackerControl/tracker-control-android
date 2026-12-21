/*
 * TrackerControl is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * TrackerControl is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with TrackerControl. If not, see <http://www.gnu.org/licenses/>.
 *
 * Copyright © 2019–2026 Konrad Kollnig
 */

package net.kollnig.missioncontrol.data;

import static net.kollnig.missioncontrol.data.TrackerCategory.UNCATEGORISED;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.util.JsonReader;
import android.util.JsonToken;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.collection.ArrayMap;
import androidx.preference.PreferenceManager;

import eu.faircode.netguard.DatabaseHelper;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import eu.faircode.netguard.DatabaseHelper;
import eu.faircode.netguard.HostsBlocklistLogic;
import eu.faircode.netguard.ServiceSinkhole;

/**
 * Loads and stores the database of known tracker companies and their domains
 */
public class TrackerList {
    private static final String TAG = TrackerList.class.getSimpleName();
    // Shared CDN registrable domains that host legitimate content for many
    // sites and therefore cause false positives when a tracker shares the same
    // infrastructure. Matched exactly against the domains listed in the
    // blocklists. Note: Cloudflare's own analytics beacon
    // (cloudflareinsights.com) is deliberately NOT ignored here so it stays
    // blockable — only the general Cloudflare CDN domain (which fronts e.g.
    // cdnjs.cloudflare.com) is whitelisted.
    private static final Set<String> ignoreDomains = new HashSet<>(Arrays.asList(
            "cloudfront.net",
            "fastly.net",
            "cloudflare.com"));
    // Mail and sign-in endpoints can inherit a tracker classification from a
    // provider's parent domain. Exempt only the exact service names (#487).
    private static final Set<String> EXCLUDED_TRACKER_HOSTS = new HashSet<>(Arrays.asList(
            "imap.gmail.com",
            "smtp.gmail.com",
            "oauth2.googleapis.com",
            "login.microsoftonline.com",
            "login.live.com",
            "api.login.yahoo.com",
            "imap.mail.yahoo.com",
            "smtp.mail.yahoo.com"));
    // Bootstrap snapshot: never published by a load, so its mode is a
    // placeholder rather than the user's. getBlockingMode falls back to the
    // preference while this is still current.
    private static volatile TrackerSnapshot trackerSnapshot = new TrackerSnapshot(
            new ConcurrentHashMap<>(), false, false, BlockingMode.getDefaultMode(), false);
    public static String TRACKER_HOSTLIST = "TRACKER_HOSTLIST";
    private static final Tracker hostlistTracker = new Tracker(TRACKER_HOSTLIST, UNCATEGORISED);
    private static volatile TrackerList instance;
    private final DatabaseHelper databaseHelper;
    
    // Lock for synchronizing tracker data reload operations
    private static final Object reloadLock = new Object();

    // Performance: Cache tracker counts to avoid full DB scans on every refresh
    private Pair<Pair<Map<Integer, Integer>, Integer>, Pair<Map<Integer, Integer>, Integer>> cachedTrackerCounts;
    private long lastTrackerCountComputeTime = 0;
    private static final long TRACKER_COUNT_CACHE_TTL_MS = 2000; // 2 second cache

    /**
     * The map and the mode flags must be published together. The map remains a
     * concurrent map because findTracker caches hosts-file-derived entries in
     * the active snapshot, while the snapshot reference itself is immutable
     * after publication.
     */
    private static final class TrackerSnapshot {
        private final Map<String, Tracker> hostnameToTracker;
        private final Map<String, Tracker> minimalHostnameToTracker;
        private final boolean domainBasedBlocking;
        private final boolean minimalBlockingMode;
        private final String blockingMode;
        // False only for the bootstrap snapshot, i.e. before any load has
        // succeeded. Distinguishes "loaded, and this is the mode it was built
        // for" from "nothing has ever loaded".
        private final boolean loaded;

        private TrackerSnapshot(Map<String, Tracker> hostnameToTracker,
                boolean domainBasedBlocking, boolean minimalBlockingMode, String blockingMode,
                boolean loaded) {
            this(hostnameToTracker, hostnameToTracker, domainBasedBlocking,
                    minimalBlockingMode, blockingMode, loaded);
        }

        private TrackerSnapshot(Map<String, Tracker> hostnameToTracker,
                Map<String, Tracker> minimalHostnameToTracker,
                boolean domainBasedBlocking, boolean minimalBlockingMode, String blockingMode,
                boolean loaded) {
            this.hostnameToTracker = hostnameToTracker;
            this.minimalHostnameToTracker = minimalHostnameToTracker;
            this.domainBasedBlocking = domainBasedBlocking;
            this.minimalBlockingMode = minimalBlockingMode;
            this.blockingMode = blockingMode;
            this.loaded = loaded;
        }
    }

    private TrackerList(Context c) {
        databaseHelper = DatabaseHelper.getInstance(c);
    }

    /**
     * Get an instance of the tracker database
     *
     * @param c Context
     * @return Instance of the tracker database
     */
    public static TrackerList getInstance(Context c) {
        TrackerList current = instance;
        if (current != null)
            return current;

        synchronized (reloadLock) {
            current = instance;
            if (current == null) {
                TrackerList created = new TrackerList(c);
                created.loadTrackers(c);
                instance = created;
                current = created;
            }

            return current;
        }
    }

    /**
     * Return the blocking mode published with the active tracker snapshot.
     * Initialising through getInstance ensures the map and mode are never read
     * from two different lifecycle states by packet-path callers.
     *
     * <p>If no load has ever succeeded there is no published mode to be
     * consistent with, so fall back to the preference. Reporting the bootstrap
     * placeholder instead would silently downgrade a Strict-mode user to the
     * default for as long as asset loading keeps failing.</p>
     */
    public static String getBlockingMode(Context c) {
        if (instance == null)
            getInstance(c);
        TrackerSnapshot snapshot = trackerSnapshot;
        return snapshot.loaded ? snapshot.blockingMode : BlockingMode.getMode(c);
    }

    static boolean isIgnoredDomain(String domain) {
        return ignoreDomains.contains(domain);
    }

    private static String normaliseHost(String hostname) {
        // DNS is case-insensitive, but the tracker/hosts lists are keyed in
        // lowercase and qnames are stored as they appear on the wire. Without
        // normalising here, a query for Graph.Facebook.Com — whether a
        // deliberate evasion or a resolver using 0x20 case randomisation —
        // would slip past detection and blocking. A trailing root-zone dot is
        // stripped too, so a hosts entry written as "ads.example." still
        // matches – the DNS parser never hands back a qname carrying one.
        return HostsBlocklistLogic.stripTrailingDot(hostname.toLowerCase(Locale.ROOT));
    }

    public static Tracker findTracker(@NonNull String hostname) {
        return lookupTracker(normaliseHost(hostname), false);
    }

    private static Tracker lookupTracker(String hostname, boolean minimal) {
        TrackerSnapshot snapshot = trackerSnapshot;
        if (minimal)
            return lookupHost(snapshot.minimalHostnameToTracker, hostname);

        Map<String, Tracker> hostnameToTracker = snapshot.hostnameToTracker;
        Tracker t = lookupHost(hostnameToTracker, hostname);

        // In minimal mode, skip hosts-file based lookups: the hosts list is a
        // blocking feature of unattributed single-domain entries, not curated
        // tracker intelligence, so it stays out of minimal-mode detection.
        if (t == null && !snapshot.minimalBlockingMode
                && ServiceSinkhole.mapHostsBlocked.containsKey(hostname))
            if (snapshot.domainBasedBlocking)
                return hostlistTracker;
            else if (EXCLUDED_TRACKER_HOSTS.contains(hostname))
                // Honor an explicit hosts-file entry without caching it as a
                // parent-domain match or reusing an existing feed entry.
                return new Tracker(hostname, UNCATEGORISED);
            else {
                t = new Tracker(hostname, UNCATEGORISED);
                Tracker existing = hostnameToTracker.putIfAbsent(hostname, t);
                return existing != null ? existing : t;
            }

        return t;
    }

    /**
     * Find a hostname in a tracker map, including its parent domains.
     */
    private static Tracker lookupHost(Map<String, Tracker> hostnameToTracker, String hostname) {
        if (EXCLUDED_TRACKER_HOSTS.contains(hostname))
            return null;

        Tracker t = hostnameToTracker.get(hostname);
        if (t != null)
            return t;

        for (int i = 0; i < hostname.length(); i++) {
            if (hostname.charAt(i) == '.') {
                t = hostnameToTracker.get(hostname.substring(i + 1));
                if (t != null)
                    return t;
            }
        }

        return null;
    }

    /**
     * Find a hostname in the DDG-only map. Unlike {@link #findTracker}, this
     * never consults or mutates the hosts-file map.
     */
    public static Tracker findMinimalTracker(@NonNull String hostname) {
        return lookupTracker(normaliseHost(hostname), true);
    }

    private static final android.util.Pair<Tracker, String> NO_MATCH = new android.util.Pair<>(null, null);

    /**
     * Resolve tracker evidence from a DNS question and its CNAME target.
     * The original question takes precedence, including explicit hosts-file entries.
     * Exact hostname exclusions also suppress matches through CNAME targets.
     */
    public static android.util.Pair<Tracker, String> findResolvedTracker(
            String question, String target, boolean minimal) {
        if (question != null) {
            String host = normaliseHost(question);
            Tracker tracker = lookupTracker(host, minimal);
            if (tracker != null)
                return new android.util.Pair<>(tracker, question);
            if (EXCLUDED_TRACKER_HOSTS.contains(host))
                return NO_MATCH;
        }
        if (target == null)
            return NO_MATCH;
        Tracker alias = lookupTracker(normaliseHost(target), minimal);
        return alias == null ? NO_MATCH : new android.util.Pair<>(alias, target);
    }

    /**
     * Whether any observed host belongs to a non-Content DDG tracker.
     */
    public static boolean isMinimallyBlocked(Tracker tracker) {
        return anyHostMatchesMinimal(tracker, true);
    }

    /**
     * Whether any observed host is known to the DDG list at all, whatever its
     * action. A tracker that is detected only through X-Ray, Disconnect or the
     * hosts file is neither blocked nor "allowed" by DDG — it is merely
     * monitored, and the UI must say so rather than implying either verdict.
     */
    public static boolean isMinimallyKnown(Tracker tracker) {
        return anyHostMatchesMinimal(tracker, false);
    }

    private static boolean anyHostMatchesMinimal(Tracker tracker, boolean requireBlocked) {
        if (tracker == null)
            return false;

        for (String host : tracker.getHosts()) {
            if (host == null)
                continue;
            String hostname = host.endsWith(" *")
                    ? host.substring(0, host.length() - 2) : host;
            Tracker minimalTracker = findMinimalTracker(hostname);
            if (minimalTracker == null)
                continue;
            if (!requireBlocked
                    || BlockingModeLogic.shouldBlockMinimalOnly(minimalTracker.category))
                return true;
        }

        return false;
    }

    /**
     * Reload tracker data from assets and publish a complete snapshot if loading
     * succeeds. This should be called when the hosts blocklist is updated to
     * ensure TrackerList stays in sync with the updated hosts.
     *
     * @param c Context
     * @return true if a complete new snapshot was published, false if the
     *         previous snapshot was retained after a loading failure
     */
    public static boolean reloadTrackerData(Context c) {
        Log.i(TAG, "Reloading tracker data");

        // loadTrackers builds and publishes under reloadLock. Readers do not
        // take the lock and continue to use the old complete snapshot while
        // assets are being parsed.
        synchronized (reloadLock) {
            // Initialise and load once on the first reload call. Do not
            // immediately load the same assets a second time.
            if (instance == null) {
                TrackerList created = new TrackerList(c);
                boolean loaded = created.loadTrackers(c);
                instance = created;
                return loaded;
            }
            return instance.loadTrackers(c);
        }
    }

    /**
     * Load tracker domain database
     *
     * @param c Context
     * @return true if all selected assets loaded successfully, false otherwise
     */
    public boolean loadTrackers(Context c) {
        synchronized (reloadLock) {
            SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(c);
            boolean domainBasedBlocking = prefs.getBoolean("domain_based_blocking",
                    prefs.getBoolean("domain_based_blocked", false));
            String blockingMode = BlockingMode.getMode(c);
            boolean minimalBlockingMode = BlockingMode.MODE_MINIMAL.equals(blockingMode);
            Map<String, Tracker> loadedTrackers = new ConcurrentHashMap<>();
            Map<String, Tracker> minimalTrackers = new HashMap<>();

            // Detection is mode-independent: every mode loads all curated lists
            // into the detection map, so the trackers list, counts, timeline and
            // traffic log show the same evidence everywhere. What minimal mode
            // narrows is *blocking*, and that verdict comes from the separate
            // DDG-only map below (see BlockingModeLogic#shouldBlockMinimalOnly).
            boolean loaded = loadXrayTrackers(c, loadedTrackers, domainBasedBlocking);
            loaded = loaded && loadDisconnectTrackers(c, loadedTrackers, domainBasedBlocking);
            loaded = loaded && loadDuckDuckGoTrackers(c, loadedTrackers, minimalTrackers,
                    domainBasedBlocking);

            if (!loaded) {
                Log.w(TAG, "Keeping previous tracker snapshot after asset loading failure");
                return false;
            }

            trackerSnapshot = new TrackerSnapshot(
                    loadedTrackers,
                    Collections.unmodifiableMap(minimalTrackers),
                    domainBasedBlocking, minimalBlockingMode, blockingMode, true);
            invalidateTrackerCountCache();
            return true;
        }
    }

    /**
     * Retrieves information about number of contacted tracking companies, for all
     * apps
     *
     * @return Number of contacted tracking companies, for all apps
     */
    public synchronized Pair<Pair<Map<Integer, Integer>, Integer>, Pair<Map<Integer, Integer>, Integer>> getTrackerCountsAndTotal() {
        // Performance: Return cached result if still valid
        long now = System.currentTimeMillis();
        if (cachedTrackerCounts != null && (now - lastTrackerCountComputeTime) < TRACKER_COUNT_CACHE_TTL_MS) {
            return cachedTrackerCounts;
        }

        Map<Integer, Set<String>> trackers = new ArrayMap<>();
        Map<Integer, Set<String>> trackersWeek = new ArrayMap<>();

        try (Cursor cursor = databaseHelper.getHosts()) {
            long limit = new Date().getTime() - 7 * 24 * 3600 * 1000L;
            if (cursor.moveToFirst()) {
                do {
                    int appUid = cursor.getInt(cursor.getColumnIndexOrThrow("uid"));
                    String hostname = cursor.getString(cursor.getColumnIndexOrThrow("daddr"));
                    Tracker tracker = findTracker(hostname);
                    checkTracker(trackers, appUid, tracker);

                    long time = cursor.getLong(cursor.getColumnIndexOrThrow("time"));
                    if (time > limit)
                        checkTracker(trackersWeek, appUid, tracker);
                } while (cursor.moveToNext());
            }
        }

        cachedTrackerCounts = new Pair<>(countTrackers(trackers), countTrackers(trackersWeek));
        lastTrackerCountComputeTime = now;
        return cachedTrackerCounts;
    }

    /**
     * Invalidate the cached tracker counts. Should be called when host data
     * changes.
     */
    public synchronized void invalidateTrackerCountCache() {
        cachedTrackerCounts = null;
    }

    /**
     * Helper method to check tracker
     *
     * @param trackers Set of seen trackers
     * @param appUid   Uid of app
     * @param tracker  Seen tracker
     */
    private void checkTracker(Map<Integer, Set<String>> trackers, int appUid, Tracker tracker) {
        Set<String> observedTrackers = trackers.get(appUid);
        if (observedTrackers == null) {
            observedTrackers = new HashSet<>();
            trackers.put(appUid, observedTrackers);
        }

        if (tracker != null)
            observedTrackers.add(tracker.getName());
    }

    /**
     * Count the number of seen trackers
     *
     * @param trackers Set of seen trackers
     * @return
     */
    @NonNull
    private Pair<Map<Integer, Integer>, Integer> countTrackers(Map<Integer, Set<String>> trackers) {
        int totalTracker = 0;
        Map<Integer, Integer> trackerCounts = new ArrayMap<>();
        for (Map.Entry<Integer, Set<String>> entry : trackers.entrySet()) {
            trackerCounts.put(entry.getKey(), entry.getValue().size());
            totalTracker += entry.getValue().size();
        }

        return new Pair<>(trackerCounts, totalTracker);
    }

    /**
     * Iterate through all recorded host contacts and identify those that belong to known trackers,
     * For each app, only the most recent tracker contact time is stored in the hashmap. Used to
     * sort by most recent tracker detection in the main app list.
     *
     * @return A map of app UIDs to their most recent tracker contact timestamp in milliseconds
     * since epoch. Apps with no tracker contacts are not included in the map.
     */
    public synchronized Map<Integer, Long> getLastTrackerTimes() {
        Map<Integer, Long> result = new HashMap<>();

        try (Cursor cursor = databaseHelper.getHosts()) {
            if (cursor.moveToFirst()) {
                do {
                    int uid = cursor.getInt(cursor.getColumnIndexOrThrow("uid"));
                    String hostname = cursor.getString(cursor.getColumnIndexOrThrow("daddr"));
                    long time = cursor.getLong(cursor.getColumnIndexOrThrow("time"));

                    Tracker tracker = findTracker(hostname);
                    if (tracker == null)
                        continue;

                    Long existing = result.get(uid);
                    if (existing == null || time > existing)
                        result.put(uid, time);

                } while (cursor.moveToNext());
            }
        }

        return result;
    }
    /**
     * Retrieve info for CSV export
     *
     * @return All logged communications about app
     */
    public Cursor getAppInfo(int uid) {
        return databaseHelper.getHosts(uid);
    }

    /**
     * Retrieves information about all seen trackers
     *
     * @return A list of seen trackers
     */
    public synchronized List<TrackerCategory> getAppTrackers(Context c, int uid) {
        Map<String, TrackerCategory> categoryToTracker = new ArrayMap<>();

        try (Cursor cursor = databaseHelper.getHosts(uid)) {
            if (cursor.moveToFirst()) {
                outer: do {
                    String host = cursor.getString(cursor.getColumnIndexOrThrow("daddr"));
                    long lastSeen = cursor.getLong(cursor.getColumnIndexOrThrow("time"));
                    int uncertainty = cursor.getInt(cursor.getColumnIndexOrThrow("uncertain"));
                    boolean uncertain = uncertainty >= DatabaseHelper.ACCESS_UNCERTAIN_MIXED_TRACKER_AND_NON_TRACKER;
                    boolean allowedInStandardMode =
                            uncertainty == DatabaseHelper.ACCESS_UNCERTAIN_MIXED_TRACKER_AND_NON_TRACKER;

                    Tracker tracker = findTracker(host);
                    if (tracker == null)
                        continue;

                    // Tracker constructor canonicalises both, but normalise
                    // defensively in case stored objects pre-date that change.
                    String category = TrackerCategory.canonicalise(tracker.category);
                    String name = tracker.getName();

                    TrackerCategory categoryCompany = categoryToTracker.get(category);
                    if (categoryCompany == null) {
                        categoryCompany = new TrackerCategory(category, lastSeen);
                        categoryToTracker.put(category, categoryCompany);
                    } else {
                        if (categoryCompany.lastSeen < lastSeen)
                            categoryCompany.lastSeen = lastSeen;
                    }

                    if (uncertain) {
                        host = host + " *";
                        categoryCompany.setUncertain(true);
                    }

                    // check if tracker has already been added
                    for (Tracker child : categoryCompany.getChildren()) {
                        if (child.name != null
                                && child.name.equals(name)) {
                            child.addHost(host);
                            if (uncertain)
                                child.setUncertain(true);
                            if (allowedInStandardMode)
                                child.setAllowedInStandardMode(true);

                            if (child.lastSeen < lastSeen)
                                child.lastSeen = lastSeen;

                            continue outer;
                        }
                    }

                    Tracker child = new Tracker(name, category, lastSeen);
                    child.addHost(host);
                    child.setUncertain(uncertain);
                    child.setAllowedInStandardMode(allowedInStandardMode);
                    categoryCompany.getChildren().add(child);
                } while (cursor.moveToNext());
            }
        }

        // map to list
        List<TrackerCategory> trackerCategoryList = new ArrayList<>(categoryToTracker.values());

        // sort lists
        Collections.sort(trackerCategoryList, (o1, o2) -> o1.getDisplayName(c).compareTo(o2.getDisplayName(c)));
        for (TrackerCategory child : trackerCategoryList)
            Collections.sort(child.getChildren(), (o1, o2) -> o2.lastSeen.compareTo(o1.lastSeen));

        return trackerCategoryList;
    }

    /**
     * Retrieve tracker companies blocked for an app in the requested period.
     * Categories are ordered by their freshest blocked contact, and companies
     * within a category are ordered by their freshest contact too.
     */
    public synchronized List<TrackerCategory> getBlockedAppTrackers(Context c, int uid, long since) {
        Map<String, TrackerCategory> categoryToTracker = new ArrayMap<>();

        try (Cursor cursor = databaseHelper.getBlockedAccess(uid, since)) {
            if (cursor.moveToFirst()) {
                outer: do {
                    String host = cursor.getString(cursor.getColumnIndexOrThrow("daddr"));
                    long lastSeen = cursor.getLong(cursor.getColumnIndexOrThrow("time"));
                    int uncertainty = cursor.getInt(cursor.getColumnIndexOrThrow("uncertain"));
                    boolean uncertain = uncertainty >= DatabaseHelper.ACCESS_UNCERTAIN_MIXED_TRACKER_AND_NON_TRACKER;
                    boolean allowedInStandardMode =
                            uncertainty == DatabaseHelper.ACCESS_UNCERTAIN_MIXED_TRACKER_AND_NON_TRACKER;

                    Tracker tracker = findTracker(host);
                    if (tracker == null)
                        continue;

                    String category = TrackerCategory.canonicalise(tracker.category);
                    String name = tracker.getName();

                    TrackerCategory categoryCompany = categoryToTracker.get(category);
                    if (categoryCompany == null) {
                        categoryCompany = new TrackerCategory(category, lastSeen);
                        categoryToTracker.put(category, categoryCompany);
                    } else if (categoryCompany.lastSeen < lastSeen)
                        categoryCompany.lastSeen = lastSeen;

                    if (uncertain) {
                        host = host + " *";
                        categoryCompany.setUncertain(true);
                    }

                    for (Tracker child : categoryCompany.getChildren()) {
                        if (child.name != null && child.name.equals(name)) {
                            child.addHost(host);
                            if (uncertain)
                                child.setUncertain(true);
                            if (allowedInStandardMode)
                                child.setAllowedInStandardMode(true);
                            if (child.lastSeen < lastSeen)
                                child.lastSeen = lastSeen;
                            continue outer;
                        }
                    }

                    Tracker child = new Tracker(name, category, lastSeen);
                    child.addHost(host);
                    child.setUncertain(uncertain);
                    child.setAllowedInStandardMode(allowedInStandardMode);
                    categoryCompany.getChildren().add(child);
                } while (cursor.moveToNext());
            }
        }

        List<TrackerCategory> trackerCategoryList = new ArrayList<>(categoryToTracker.values());
        Collections.sort(trackerCategoryList, (o1, o2) -> Long.compare(o2.lastSeen, o1.lastSeen));
        for (TrackerCategory category : trackerCategoryList)
            Collections.sort(category.getChildren(), (o1, o2) -> o2.lastSeen.compareTo(o1.lastSeen));

        return trackerCategoryList;
    }

    /**
     * Retrieve tracker companies blocked in the last 24 hours.
     */
    public synchronized List<TrackerCategory> getBlockedAppTrackers(Context c, int uid) {
        return getBlockedAppTrackers(c, uid, System.currentTimeMillis() - 24L * 60L * 60L * 1000L);
    }

    /**
     * Loads X-Ray tracker list
     *
     * @param c Context
     */
    private boolean loadXrayTrackers(Context c, Map<String, Tracker> hostnameToTracker,
            boolean domainBasedBlocking) {
        // Keep track of parent companies
        Map<String, Tracker> rootParents = new HashMap<>();

        // Stream-parse to avoid materialising the whole file as a String plus a
        // JSONArray DOM (three transient copies). Produces the exact same map as
        // the previous DOM-based parse. See loadTrackers() footprint notes (#405).
        try (InputStream is = c.getAssets().open("xray-blacklist.json");
             JsonReader reader = new JsonReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            // Each JSON array entry contains a tracker company with its domains
            reader.beginArray();
            while (reader.hasNext()) {
                // Field order is not guaranteed and the resolved company name
                // (possibly root_parent) must be known before domains are
                // attached, so collect the fields we need first.
                String ownerName = null;
                String rootParent = null;
                String country = null;
                boolean necessary = false;
                List<String> doms = new ArrayList<>();

                reader.beginObject();
                while (reader.hasNext()) {
                    switch (reader.nextName()) {
                        case "owner_name":
                            ownerName = reader.nextString();
                            break;
                        case "root_parent":
                            // Mirror JSONObject.isNull(): an explicit null (or an
                            // absent key) leaves rootParent null and is ignored.
                            if (reader.peek() == JsonToken.NULL)
                                reader.nextNull();
                            else
                                rootParent = reader.nextString();
                            break;
                        case "necessary":
                            necessary = reader.nextBoolean();
                            break;
                        case "country":
                            country = reader.nextString();
                            break;
                        case "doms":
                            reader.beginArray();
                            while (reader.hasNext())
                                doms.add(reader.nextString());
                            reader.endArray();
                            break;
                        default:
                            reader.skipValue();
                            break;
                    }
                }
                reader.endObject();

                String name = ownerName;
                // Necessary tracker are identified at lowest company level
                if (rootParent != null && !necessary)
                    name = rootParent;

                // Check if we've seen a tracker from the same root company
                Tracker tracker = rootParents.get(name);
                if (tracker == null) {
                    String category = necessary ? "Content" : UNCATEGORISED;
                    tracker = new Tracker(name, category);
                    tracker.country = country;
                    rootParents.put(name, tracker);
                }

                // Add domains to tracker map
                for (String dom : doms) {
                    if (isIgnoredDomain(dom))
                        continue;

                    addTrackerDomain(tracker, dom, hostnameToTracker, domainBasedBlocking);
                }
            }
            reader.endArray();
            return true;
        } catch (IOException | IllegalStateException e) {
            Log.e(TAG, "Loading X-Ray list failed.. ", e);
            return false;
        }
    }

    /**
     * Load DuckDuckGo tracker list
     *
     * @param c Context
     */
    private boolean loadDuckDuckGoTrackers(Context c, Map<String, Tracker> hostnameToTracker,
            Map<String, Tracker> minimalHostnameToTracker, boolean domainBasedBlocking) {
        // Stream-parse to avoid materialising the whole file as a String plus a
        // JSONObject DOM. Produces the exact same map as the previous DOM-based
        // parse (this list is loaded in every mode, so it also helps minimal mode).
        try (InputStream is = c.getAssets().open("duckduckgo-android-tds.json");
             JsonReader reader = new JsonReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            reader.beginObject();
            while (reader.hasNext()) {
                if (!"trackers".equals(reader.nextName())) {
                    reader.skipValue();
                    continue;
                }

                // Iterate through all tracker domains
                reader.beginObject();
                while (reader.hasNext()) {
                    String domain = reader.nextName();

                    // We only need the owner's display name and the default action
                    // from each entry; everything else is skipped.
                    String displayName = null;
                    String defaultAction = null;

                    reader.beginObject();
                    while (reader.hasNext()) {
                        switch (reader.nextName()) {
                            case "owner":
                                reader.beginObject();
                                while (reader.hasNext()) {
                                    if ("displayName".equals(reader.nextName()))
                                        displayName = reader.nextString();
                                    else
                                        reader.skipValue();
                                }
                                reader.endObject();
                                break;
                            case "default":
                                defaultAction = reader.nextString();
                                break;
                            default:
                                reader.skipValue();
                                break;
                        }
                    }
                    reader.endObject();

                    // Skip CDN domains that would cause false positives
                    if (isIgnoredDomain(domain))
                        continue;

                    // Keep the DDG category before checking whether another
                    // blocklist already claimed the domain in the main map.
                    String category;
                    if ("ignore".equals(defaultAction)) {
                        category = "Content"; // Similar to necessary trackers
                    } else {
                        category = UNCATEGORISED; // Default to uncategorised instead of Advertisement
                    }

                    Tracker tracker = new Tracker(displayName, category);
                    addTrackerDomain(tracker, domain, minimalHostnameToTracker, domainBasedBlocking);

                    // Check if tracker already exists (e.g., from Disconnect list)
                    Tracker existingTracker = hostnameToTracker.get(domain);

                    // Only add/overwrite if:
                    // 1. Tracker doesn't exist yet, OR
                    // 2. Existing tracker has "Content" category (which can be overwritten)
                    if (existingTracker != null && !"Content".equals(existingTracker.category)) {
                        // Don't overwrite non-Content categories from Disconnect
                        continue;
                    }

                    // Add domain to tracker map
                    addTrackerDomain(tracker, domain, hostnameToTracker, domainBasedBlocking);
                }
                reader.endObject();
            }
            reader.endObject();
            return true;
        } catch (IOException | IllegalStateException e) {
            Log.e(TAG, "Loading DuckDuckGo list failed.. ", e);
            return false;
        }
    }

    /**
     * Load Disconnect.me tracker list
     *
     * @param c Context
     */
    private boolean loadDisconnectTrackers(Context c, Map<String, Tracker> hostnameToTracker,
            boolean domainBasedBlocking) {
        /*
         * Read domain list:
         *
         * File is a reversed string, because some anti-virus scanners found the list
         * suspicious
         * More here:
         * https://github.com/TrackerControl/tracker-control-android/issues/30
         */
        try (DataInputStream is = new DataInputStream(
                c.getAssets().open("disconnect-blacklist.reversed.json"))) {
            int size = is.available();
            byte[] buffer = new byte[size];
            if (size <= 0)
                throw new IOException("No bytes read.");
            is.readFully(buffer);

            String reversedJson = new String(buffer, StandardCharsets.UTF_8);
            String json = new StringBuilder(reversedJson).reverse().toString();

            // Stream-parse the (un-reversed) JSON instead of building a full
            // JSONObject DOM on top of the two String copies already required by
            // the reversal. Traversal mirrors the previous DOM walk exactly.
            try (JsonReader reader = new JsonReader(new StringReader(json))) {
                reader.beginObject();
                while (reader.hasNext()) {
                    if (!"categories".equals(reader.nextName())) {
                        reader.skipValue();
                        continue;
                    }

                    reader.beginObject();
                    while (reader.hasNext()) {
                        String categoryName = reader.nextName();

                        // Map Disconnect's category names onto our UI buckets. The
                        // mapping lives in TrackerCategory so it is a single source
                        // of truth that DisconnectCategoryCoverageTest can verify.
                        String canonicalCategory = TrackerCategory.mapDisconnectCategory(categoryName);

                        reader.beginArray();
                        while (reader.hasNext()) {
                            // Each element is a single-key object:
                            // { trackerName: { homeUrl: [dom, ...], ... } }
                            reader.beginObject();
                            // Only the first key (the tracker name) is used, matching
                            // the previous jsonTracker.keys().next() behaviour; any
                            // further keys are skipped.
                            boolean trackerConsumed = false;
                            while (reader.hasNext()) {
                                String trackerName = reader.nextName();
                                if (trackerConsumed) {
                                    reader.skipValue();
                                    continue;
                                }
                                trackerConsumed = true;

                                Tracker tracker = new Tracker(trackerName, canonicalCategory);

                                // Parse tracker domains
                                reader.beginObject();
                                while (reader.hasNext()) {
                                    reader.nextName(); // tracker home URL (unused)

                                    // Skip non-domain fields (mirrors the previous
                                    // instanceof JSONArray check).
                                    if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                                        reader.skipValue();
                                        continue;
                                    }

                                    reader.beginArray();
                                    while (reader.hasNext()) {
                                        String dom = reader.nextString();

                                        if (isIgnoredDomain(dom))
                                            continue;

                                        addTrackerDomain(tracker, dom, hostnameToTracker, domainBasedBlocking);
                                    }
                                    reader.endArray();
                                }
                                reader.endObject();
                            }
                            reader.endObject();
                        }
                        reader.endArray();
                    }
                    reader.endObject();
                }
                reader.endObject();
            }
            return true;
        } catch (IOException | IllegalStateException e) {
            Log.e(TAG, "Loading Disconnect.me list failed.. ", e);
            return false;
        }
    }

    /**
     * Internal method to add tracker to the tracker database that is used at
     * runtime
     *
     * @param tracker Tracker to be added
     * @param dom     Domain to be added
     */
    private void addTrackerDomain(Tracker tracker, String dom, Map<String, Tracker> hostnameToTracker,
            boolean domainBasedBlocking) {
        if (domainBasedBlocking) {
            Tracker t = new Tracker(dom + " (" + tracker.getName() + ")", tracker.category);
            t.country = tracker.country;
            hostnameToTracker.put(dom, t);
        } else
            hostnameToTracker.put(dom, tracker);
    }

}
