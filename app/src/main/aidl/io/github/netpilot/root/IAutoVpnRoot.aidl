package io.github.netpilot.root;

import io.github.netpilot.root.IRootEnvCallback;

interface IAutoVpnRoot {
    void registerCallback(IRootEnvCallback callback);
    void unregisterCallback(IRootEnvCallback callback);
    String getStatusJson();
    String getLogsJson();
    void clearLogs();
    void updateConfig(String configJson);
    void startAutomation(String configJson);
    void stopAutomation();
    void resumeFromOverride();
    void retryNow();
    void requestRefresh();
    void notifyUiClosed();
    List<String> getSavedWifiSsids();
    String startSfa();
    String stopSfa();
}
