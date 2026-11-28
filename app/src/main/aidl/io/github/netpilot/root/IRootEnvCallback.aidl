package io.github.netpilot.root;

oneway interface IRootEnvCallback {
    void onStatusChanged(String statusJson);
    void onLogsChanged(String logsJson);
    void onAlert(String title, String body);
}
