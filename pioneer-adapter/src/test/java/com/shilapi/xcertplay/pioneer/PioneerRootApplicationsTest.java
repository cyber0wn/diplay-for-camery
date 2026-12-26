package com.shilapi.xcertplay.pioneer;

import android.content.ComponentName;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 25, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class PioneerRootApplicationsTest {
    private static class Packages implements PioneerRootApplications.Packages {
        int setting, writes, user, flags; boolean installed = true, uncertain;
        String name, caller;
        public ApplicationInfo application(String name, int user) {
            ApplicationInfo info = new ApplicationInfo();
            info.flags = installed ? ApplicationInfo.FLAG_INSTALLED : 0; info.enabled = true;
            return info;
        }
        public int enabledSetting(String name, int user) { return setting; }
        public void setEnabled(String name, int state, int flags, int user, String caller) throws Exception {
            writes++; this.name = name; setting = state; this.flags = flags; this.user = user; this.caller = caller;
            if (uncertain) throw new IOException("lost reply");
        }
    }
    private JSONObject owner() throws Exception {
        return new JSONObject().put("uid", 1010001).put("package", "com.gtmc.app.fengyunyx.b819");
    }
    private JSONObject set(boolean disabled) throws Exception {
        return new JSONObject().put("action", "SET").put("target", "amap").put("disabled", disabled);
    }
    @Test public void scopesMutationAndReadsActualState() throws Exception {
        Packages packages = new Packages();
        assertEquals("DISABLED", PioneerRootApplications.handle(set(true), owner(), packages).getJSONObject("app").getString("state"));
        assertEquals(10, packages.user); assertEquals(0, packages.flags); assertEquals(3, packages.setting);
        assertEquals("com.autonavi.amapauto", packages.name);
        assertEquals(owner().getString("package"), packages.caller);
        PioneerRootApplications.handle(set(true), owner(), packages);
        assertEquals(1, packages.writes);
        assertEquals("ENABLED", PioneerRootApplications.handle(set(false), owner(), packages).getJSONObject("app").getString("state"));
        assertEquals(1, packages.setting);
    }
    @Test public void absentApplicationNeverMutates() throws Exception {
        Packages packages = new Packages(); packages.installed = false;
        assertEquals("NOT_INSTALLED", PioneerRootApplications.handle(set(true), owner(), packages).getJSONObject("app").getString("state"));
        assertEquals(0, packages.writes);
    }
    @Test public void rejectsInjectedTargetUserAndStringBoolean() throws Exception {
        for (JSONObject request : new JSONObject[] {set(true).put("target", "android"),
            set(true).put("user", 0), set(true).put("disabled", "true")}) {
            Packages packages = new Packages();
            assertThrows(IOException.class, () -> PioneerRootApplications.handle(request, owner(), packages));
            assertEquals(0, packages.writes);
        }
    }
    @Test public void uncertainMutationIsNotReplayed() throws Exception {
        Packages packages = new Packages(); packages.uncertain = true;
        assertThrows(PioneerRootIpc.CompletionUnknown.class,
            () -> PioneerRootApplications.handle(set(true), owner(), packages));
        assertEquals(1, packages.writes); assertEquals(3, packages.setting);
        assertEquals("DISABLED", PioneerRootApplications.handle(new JSONObject().put("action", "STATUS"), owner(), packages)
            .getJSONArray("apps").getJSONObject(0).getString("state"));
        assertEquals(1, packages.writes);
    }
    @Test public void componentGroupDisablesAndRestoresWithoutKillingHostApp() throws Exception {
        Map<String, Integer> compStates = new HashMap<>();
        List<String> compCalls = new ArrayList<>();
        List<Integer> callStates = new ArrayList<>();
        List<Integer> callFlags = new ArrayList<>();
        String expectedCaller = owner().getString("package");
        Packages packages = new Packages() {
            @Override public ApplicationInfo application(String name, int user) {
                ApplicationInfo info = new ApplicationInfo();
                info.flags = ApplicationInfo.FLAG_INSTALLED; info.enabled = true;
                return info;
            }
            @Override public int enabledSetting(String name, int user) {
                fail("must not query package enabled setting for component group");
                return 0;
            }
            @Override public void setEnabled(String name, int state, int flags, int user, String caller) {
                fail("must not call package-level setEnabled for component group");
            }
            @Override public int componentEnabledSetting(ComponentName component, int user) {
                return compStates.getOrDefault(component.flattenToString(), PackageManager.COMPONENT_ENABLED_STATE_DEFAULT);
            }
            @Override public void setComponentEnabled(ComponentName component, int state, int flags, int user, String caller) {
                assertEquals(10, user);
                assertEquals(expectedCaller, caller);
                compCalls.add(component.flattenToString());
                callStates.add(state);
                callFlags.add(flags);
                compStates.put(component.flattenToString(), state);
            }
        };
        JSONObject disableReq = new JSONObject().put("action", "SET").put("target", "kingcard_popup").put("disabled", true);
        assertEquals("DISABLED", PioneerRootApplications.handle(disableReq, owner(), packages).getJSONObject("app").getString("state"));
        assertEquals(3, compCalls.size());
        for (int s : callStates) assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, s);
        for (int f : callFlags) assertEquals(PackageManager.DONT_KILL_APP, f);
        compCalls.clear(); callStates.clear(); callFlags.clear();
        JSONObject enableReq = new JSONObject().put("action", "SET").put("target", "kingcard_popup").put("disabled", false);
        assertEquals("ENABLED", PioneerRootApplications.handle(enableReq, owner(), packages).getJSONObject("app").getString("state"));
        assertEquals(3, compCalls.size());
        for (int s : callStates) assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, s);
        for (int f : callFlags) assertEquals(PackageManager.DONT_KILL_APP, f);
    }
}
