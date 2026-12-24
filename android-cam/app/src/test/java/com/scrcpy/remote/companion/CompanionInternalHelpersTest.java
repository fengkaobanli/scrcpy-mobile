package com.scrcpy.remote.companion;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CompanionInternalHelpersTest {

    @Test
    public void isIgnoredSelfPackage_filtersUnifiedAndLegacySelfPackages() {
        assertTrue(CompanionNotificationListener.isIgnoredSelfPackage(null, "com.fengkaobanli.scrcpycam"));
        assertTrue(CompanionNotificationListener.isIgnoredSelfPackage(null, "com.scrcpy.remote.companion"));
        assertTrue(CompanionNotificationListener.isIgnoredSelfPackage(null, ""));
        assertTrue(CompanionNotificationListener.isIgnoredSelfPackage(null, null));
        assertFalse(CompanionNotificationListener.isIgnoredSelfPackage(null, "com.tencent.mm"));
        assertFalse(CompanionNotificationListener.isIgnoredSelfPackage(null, "com.spotify.music"));
    }
}
