package com.shilapi.xcertplay.pioneer;

import java.io.IOException;

/** The complete allowlist for vehicle application management. Package names never come from IPC. */
public enum PioneerManagedApplication {
    AMAP("amap", "com.autonavi.amapauto"),
    TENCENT_MAP("tencent_map", "com.tencent.wecarnavi"),
    TENCENT_SPEECH("tencent_speech", "com.tencent.wecarspeech"),
    EOM("eom", "jp.pioneer.ceam.eom"),
    KINGCARD_POPUP("kingcard_popup", "jp.pioneer.ceam.home", new String[][]{
        {"jp.pioneer.ceam.home", "jp.pioneer.ceam.home.screens.screen.MM_07_02_09"},
        {"jp.pioneer.ceam.home", "com.tencent.kingcardsdk.ui.MemberActivity"},
        {"jp.pioneer.ceam.sysview", "com.tencent.kingcardsdk.ui.MemberActivity"},
    });

    public final String id, packageName;
    public final String[][] components;
    PioneerManagedApplication(String id, String packageName) { this(id, packageName, null); }
    PioneerManagedApplication(String id, String packageName, String[][] components) {
        this.id = id; this.packageName = packageName; this.components = components;
    }
    public boolean isComponentGroup() { return components != null && components.length > 0; }
    public static PioneerManagedApplication fromId(String id) throws IOException {
        for (PioneerManagedApplication app : values()) if (app.id.equals(id)) return app;
        throw new IOException("APPLICATION_NOT_ALLOWED");
    }
}
