/*
 * Copyright (C) 2026 The Calyx Institute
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

package com.android.server.location;

import android.app.AlarmManager.OnAlarmListener;
import android.content.Context;
import android.database.ContentObserver;
import android.location.provider.IProviderRequestListener;
import android.location.provider.ProviderRequest;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.ArraySet;
import android.util.Log;

import com.android.internal.annotations.GuardedBy;
import com.android.server.FgThread;
import com.android.server.location.injector.Injector;
import com.android.server.location.injector.UserInfoHelper.UserListener;
import com.android.server.location.provider.LocationProviderManager;

/**
 * Turns location off for the current user once no location provider has been in use for the
 * duration set in {@link Settings.Secure#LOCATION_OFF_TIMEOUT}.
 */
final class LocationOffTimeoutHelper {

    private static final String TAG = LocationManagerService.TAG;

    private final Context mContext;
    private final Injector mInjector;

    private final Object mLock = new Object();

    // names of the non-passive providers which currently have an active request
    @GuardedBy("mLock")
    private final ArraySet<String> mActiveProviders = new ArraySet<>();

    @GuardedBy("mLock")
    private boolean mReady;

    @GuardedBy("mLock")
    private boolean mAlarmSet;

    private final OnAlarmListener mTimeoutListener = this::onTimeout;

    LocationOffTimeoutHelper(Context context, Injector injector) {
        mContext = context;
        mInjector = injector;
    }

    void onSystemReady() {
        mContext.getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.LOCATION_OFF_TIMEOUT), false,
                new ContentObserver(FgThread.getHandler()) {
                    @Override
                    public void onChange(boolean selfChange) {
                        update(/* restart= */ true);
                    }
                }, UserHandle.USER_ALL);
        mInjector.getSettingsHelper().addOnLocationEnabledChangedListener(
                userId -> update(/* restart= */ false));
        mInjector.getUserInfoHelper().addListener((userId, change) -> {
            if (change == UserListener.CURRENT_USER_CHANGED) {
                update(/* restart= */ true);
            }
        });

        synchronized (mLock) {
            mReady = true;
            updateAlarmLocked(/* restart= */ true);
        }
    }

    /** Starts tracking whether the given (non-passive) provider is in use. */
    void addProviderManager(LocationProviderManager manager) {
        manager.addProviderRequestListener(new IProviderRequestListener.Stub() {
            @Override
            public void onProviderRequestChanged(String provider, ProviderRequest request) {
                synchronized (mLock) {
                    boolean changed = request.isActive()
                            ? mActiveProviders.add(provider)
                            : mActiveProviders.remove(provider);
                    if (changed) {
                        updateAlarmLocked(/* restart= */ false);
                    }
                }
            }
        });
    }

    /** Stops tracking the given provider. */
    void removeProviderManager(LocationProviderManager manager) {
        synchronized (mLock) {
            if (mActiveProviders.remove(manager.getName())) {
                updateAlarmLocked(/* restart= */ false);
            }
        }
    }

    private void update(boolean restart) {
        synchronized (mLock) {
            updateAlarmLocked(restart);
        }
    }

    /**
     * Arms the alarm when location is enabled for the current user and unused, and cancels it
     * otherwise. If {@code restart} is true, an armed alarm is rescheduled from now.
     */
    @GuardedBy("mLock")
    private void updateAlarmLocked(boolean restart) {
        boolean shouldArm = false;
        long timeoutMs = 0;
        if (mReady && mActiveProviders.isEmpty()) {
            int userId = mInjector.getUserInfoHelper().getCurrentUserId();
            timeoutMs = getTimeoutMs(userId);
            shouldArm = timeoutMs > 0 && mInjector.getSettingsHelper().isLocationEnabled(userId);
        }

        if (mAlarmSet && (!shouldArm || restart)) {
            mInjector.getAlarmHelper().cancel(mTimeoutListener);
            mAlarmSet = false;
        }
        if (shouldArm && !mAlarmSet) {
            mInjector.getAlarmHelper().setDelayedAlarm(timeoutMs, mTimeoutListener, null);
            mAlarmSet = true;
        }
    }

    private void onTimeout() {
        int userId;
        synchronized (mLock) {
            mAlarmSet = false;
            userId = mInjector.getUserInfoHelper().getCurrentUserId();
            if (!mActiveProviders.isEmpty() || getTimeoutMs(userId) <= 0
                    || !mInjector.getSettingsHelper().isLocationEnabled(userId)) {
                updateAlarmLocked(/* restart= */ false);
                return;
            }
            if (mInjector.getEmergencyHelper().isInEmergency(0)) {
                // never turn location off during an emergency, try again later
                updateAlarmLocked(/* restart= */ false);
                return;
            }
        }

        Log.i(TAG, "[u" + userId + "] location unused, turning off after timeout");
        mInjector.getSettingsHelper().setLocationEnabled(false, userId);
    }

    private long getTimeoutMs(int userId) {
        return Settings.Secure.getLongForUser(mContext.getContentResolver(),
                Settings.Secure.LOCATION_OFF_TIMEOUT, 0, userId);
    }
}
