# libsu ships its own consumer R8 rules (Shell.Initializer / RootService
# subclasses); nothing in this app needs a blanket keep.

# Invoked via app_process from root shell to switch the default data SIM.
-keep class dev.qcom.bandmenu.DataSimHelper {
    public static void main(java.lang.String[]);
}
