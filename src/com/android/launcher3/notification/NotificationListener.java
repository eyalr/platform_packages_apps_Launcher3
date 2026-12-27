/*
 * Copyright (C) 2017 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.launcher3.notification;

import static com.android.launcher3.util.Executors.MAIN_EXECUTOR;
import static com.android.launcher3.util.Executors.UI_HELPER_EXECUTOR;
import static com.android.launcher3.util.SettingsCache.NOTIFICATION_BADGING_URI;

import static java.util.Collections.emptyList;

import android.app.Notification;
import android.app.NotificationChannel;
import android.os.Handler;
import android.os.Message;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.WorkerThread;

import com.android.launcher3.dagger.LauncherComponentProvider;
import com.android.launcher3.dot.DotInfo;
import com.android.launcher3.util.PackageUserKey;
import com.android.launcher3.util.SafeCloseable;
import com.android.launcher3.util.SettingsCache;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * A {@link NotificationListenerService} that sends updates to
 * {@link NotificationRepository} when notifications are posted or canceled,
 * as well and when this service first connects.
 */
public class NotificationListener extends NotificationListenerService {

    public static final String TAG = "NotificationListener";

    private static final int MSG_NOTIFICATION_POSTED = 1;
    private static final int MSG_NOTIFICATION_REMOVED = 2;
    private static final int MSG_NOTIFICATION_FULL_REFRESH = 3;

    private final Handler mWorkerHandler;
    private final Ranking mTempRanking = new Ranking();

    private boolean mIsConnected = false;

    /** Maps packages to their DotInfo's . */
    private final Map<PackageUserKey, DotInfo> mPackageUserToDotInfos = new HashMap<>();

    private SettingsCache mSettingsCache;
    private @Nullable SafeCloseable mSettingCacheSafeCloseable;

    public NotificationListener() {
        mWorkerHandler = new Handler(UI_HELPER_EXECUTOR.getLooper(), this::handleWorkerMessage);
    }

    private boolean handleWorkerMessage(Message message) {
        switch (message.what) {
            case MSG_NOTIFICATION_POSTED: {
                StatusBarNotification sbn = (StatusBarNotification) message.obj;
                if (notificationIsValidForUI(sbn)) {
                    handleNotificationPosted(sbn);
                } else {
                    handleNotificationRemoved(sbn);
                }
                return true;
            }
            case MSG_NOTIFICATION_REMOVED: {
                StatusBarNotification sbn = (StatusBarNotification) message.obj;
                handleNotificationRemoved(sbn);
                return true;
            }
            case MSG_NOTIFICATION_FULL_REFRESH:
                handleNotificationFullRefresh(mIsConnected
                        ? Arrays.stream(getActiveNotificationsSafely())
                            .filter(this::notificationIsValidForUI)
                            .toList()
                        : emptyList());
                return true;
        }
        return false;
    }

    private boolean addOrUpdateDotInfo(
            PackageUserKey packageUserKey, StatusBarNotification notification) {
        DotInfo curDotInfo = mPackageUserToDotInfos.get(packageUserKey);
        DotInfo.Builder builder = new DotInfo.Builder(curDotInfo);
        if (builder.addOrUpdateNotificationKey(
                NotificationKeyData.fromNotification(notification))) {
            mPackageUserToDotInfos.put(packageUserKey, builder.build());
            return true;
        }
        return false;
    }

    private boolean removeDotInfo(
            PackageUserKey packageUserKey, StatusBarNotification notification) {
        DotInfo oldDotInfo = mPackageUserToDotInfos.get(packageUserKey);
        if (oldDotInfo != null) {
            DotInfo.Builder builder = new DotInfo.Builder(oldDotInfo);
            if (builder.removeNotificationKey(
                    NotificationKeyData.fromNotification(notification))) {
                DotInfo newDotInfo = builder.build();
                if (newDotInfo.getNotificationKeys().isEmpty()) {
                    mPackageUserToDotInfos.remove(packageUserKey);
                } else {
                    mPackageUserToDotInfos.put(packageUserKey, newDotInfo);
                }
                return true;
            }
        }
        return false;
    }

    private void handleNotificationPosted(StatusBarNotification sbn) {
        PackageUserKey postedPackageUserKey = PackageUserKey.fromNotification(sbn);
        if (addOrUpdateDotInfo(postedPackageUserKey, sbn)) {
            dispatchUpdate(postedPackageUserKey::equals);
        }
    }

    private void handleNotificationRemoved(StatusBarNotification sbn) {
        PackageUserKey removedPackageUserKey = PackageUserKey.fromNotification(sbn);
        if (removeDotInfo(removedPackageUserKey, sbn)) {
            dispatchUpdate(removedPackageUserKey::equals);
        }
    }

    private void handleNotificationFullRefresh(List<StatusBarNotification> activeNotifications) {
        // This will contain the PackageUserKeys which have updated dots.
        HashMap<PackageUserKey, DotInfo> updatedDots = new HashMap<>(mPackageUserToDotInfos);
        mPackageUserToDotInfos.clear();
        for (StatusBarNotification notification : activeNotifications) {
            PackageUserKey packageUserKey = PackageUserKey.fromNotification(notification);
            addOrUpdateDotInfo(packageUserKey, notification);
        }

        // Add and remove from updatedDots so it contains the PackageUserKeys of updated dots.
        for (PackageUserKey packageUserKey : mPackageUserToDotInfos.keySet()) {
            DotInfo prevDot = updatedDots.get(packageUserKey);
            DotInfo newDot = mPackageUserToDotInfos.get(packageUserKey);
            if (prevDot == null
                    || prevDot.getNotificationCount() != newDot.getNotificationCount()) {
                updatedDots.put(packageUserKey, newDot);
            } else {
                // No need to update the dot if it already existed (no visual change).
                // Note that if the dot was removed entirely, we wouldn't reach this point
                // because this loop only includes active notifications added above.
                updatedDots.remove(packageUserKey);
            }
        }
        if (!updatedDots.isEmpty()) {
            dispatchUpdate(updatedDots::containsKey);
        }
    }

    private void dispatchUpdate(Predicate<PackageUserKey> updatedDots) {
        LauncherComponentProvider.get(this).getNotificationRepository().dispatchUpdate(
                new HashMap<>(mPackageUserToDotInfos), updatedDots);
    }

    private @NonNull StatusBarNotification[] getActiveNotificationsSafely() {
        StatusBarNotification[] result = null;
        try {
            result = getActiveNotifications(null);
        } catch (SecurityException e) {
            Log.e(TAG, "SecurityException: failed to fetch notifications");
        }
        return result == null ? new StatusBarNotification[0] : result;
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        Log.i(TAG, "onListenerConnected");
        mIsConnected = true;

        // Register an observer to rebind the notification listener when dots are re-enabled.
        mSettingsCache = SettingsCache.INSTANCE.get(this);
        mSettingCacheSafeCloseable = mSettingsCache.getListenableRef(NOTIFICATION_BADGING_URI)
                .forEach(MAIN_EXECUTOR, (dotsEnabled) -> {
                    onNotificationSettingsChanged(dotsEnabled);
                    return null;
                });

        onNotificationFullRefresh();
    }

    private void onNotificationSettingsChanged(boolean areNotificationDotsEnabled) {
        if (!areNotificationDotsEnabled && mIsConnected) {
            requestUnbind();
        }
    }

    private void onNotificationFullRefresh() {
        mWorkerHandler.obtainMessage(MSG_NOTIFICATION_FULL_REFRESH).sendToTarget();
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        Log.i(TAG, "onListenerDisconnected");
        mIsConnected = false;
        if (mSettingCacheSafeCloseable != null) {
            mSettingCacheSafeCloseable.close();
            mSettingCacheSafeCloseable = null;
        }
        onNotificationFullRefresh();
    }

    @Override
    public void onNotificationPosted(final StatusBarNotification sbn) {
        if (sbn != null) {
            mWorkerHandler.obtainMessage(MSG_NOTIFICATION_POSTED, sbn).sendToTarget();
        }
    }

    @Override
    public void onNotificationRemoved(final StatusBarNotification sbn) {
        if (sbn != null) {
            mWorkerHandler.obtainMessage(MSG_NOTIFICATION_REMOVED, sbn).sendToTarget();
        }
    }

    /**
     * Returns true for notifications that have an intent and are not headers for grouped
     * notifications and should be shown in the notification popup.
     */
    @WorkerThread
    private boolean notificationIsValidForUI(StatusBarNotification sbn) {
        Notification notification = sbn.getNotification();

        getCurrentRanking().getRanking(sbn.getKey(), mTempRanking);
        if (!mTempRanking.canShowBadge()) {
            return false;
        }
        if (mTempRanking.getChannel().getId().equals(NotificationChannel.DEFAULT_CHANNEL_ID)) {
            // Special filtering for the default, legacy "Miscellaneous" channel.
            if ((notification.flags & Notification.FLAG_ONGOING_EVENT) != 0) {
                return false;
            }
        }

        CharSequence title = notification.extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence text = notification.extras.getCharSequence(Notification.EXTRA_TEXT);
        boolean missingTitleAndText = TextUtils.isEmpty(title) && TextUtils.isEmpty(text);
        boolean isGroupHeader = (notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0;
        return !isGroupHeader && !missingTitleAndText;
    }
}
