package dev.daijro.honeydew;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.os.Build;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Metadata-only AAP service discovery.
 *
 * This intentionally does not bind to a service or instantiate native plugin code. The native AAP host
 * lifecycle/audio bridge is a separate step and must use AAP's Binder/shared-memory protocol.
 */
public final class AapPluginCatalog {
    private static final String SERVICE_ACTION = "org.androidaudioplugin.AudioPluginService.V4";
    private static final String PLUGINS_METADATA = SERVICE_ACTION + "#Plugins";

    private AapPluginCatalog() {}

    public static String query(Context context) {
        JSONArray plugins = new JSONArray();
        JSONArray errors = new JSONArray();
        int scanned = 0;

        try {
            PackageManager manager = context.getPackageManager();
            Intent intent = new Intent(SERVICE_ACTION);
            List<ResolveInfo> services = manager.queryIntentServices(intent, PackageManager.GET_META_DATA);
            Collections.sort(services, Comparator.comparing(
                    item -> item.serviceInfo == null ? "" :
                            item.serviceInfo.packageName + "/" + item.serviceInfo.name));

            for (ResolveInfo resolve : services) {
                ServiceInfo service = resolve.serviceInfo;
                if (service == null) continue;
                scanned++;
                try {
                    Bundle metadata = service.metaData;
                    int resourceId = metadata == null ? 0 : metadata.getInt(PLUGINS_METADATA, 0);
                    if (resourceId == 0) {
                        addError(errors, service, "AAP service has no #Plugins XML metadata resource");
                        continue;
                    }

                    Resources resources = manager.getResourcesForApplication(service.applicationInfo);
                    XmlResourceParser parser = resources.getXml(resourceId);
                    int before = plugins.length();
                    try {
                        int event = parser.getEventType();
                        while (event != XmlResourceParser.END_DOCUMENT) {
                            if (event == XmlResourceParser.START_TAG && "plugin".equals(parser.getName())) {
                                String id = attribute(parser, "unique-id");
                                String name = attribute(parser, "name");
                                String vendor = firstAttribute(parser, "developer", "manufacturer", "author");
                                String version = attribute(parser, "version");
                                String category = attribute(parser, "category");
                                String library = attribute(parser, "library");
                                String entrypoint = attribute(parser, "entrypoint");
                                String icon = attribute(parser, "icon");
                                if (id.isEmpty() || name.isEmpty() || library.isEmpty()) {
                                    addError(errors, service,
                                            "AAP plugin metadata is missing unique-id, name, or library");
                                } else {
                                    JSONObject item = new JSONObject();
                                    item.put("packageName", service.packageName);
                                    item.put("serviceName", service.name);
                                    item.put("serviceLabel", String.valueOf(resolve.loadLabel(manager)));
                                    item.put("pluginId", id);
                                    item.put("name", name);
                                    item.put("vendor", vendor);
                                    item.put("version", version);
                                    item.put("category", category);
                                    item.put("library", library);
                                    item.put("entrypoint", entrypoint);
                                    item.put("icon", icon);
                                    plugins.put(item);
                                }
                            }
                            event = parser.next();
                        }
                    } finally {
                        parser.close();
                    }
                    if (plugins.length() == before) {
                        addError(errors, service, "AAP metadata contains no valid plugin entries");
                    }
                } catch (Exception exception) {
                    addError(errors, service, exception.getClass().getSimpleName() + ": " +
                            String.valueOf(exception.getMessage()));
                }
            }

            JSONObject result = new JSONObject();
            result.put("hostSupported", Build.VERSION.SDK_INT >= 29);
            result.put("androidApi", Build.VERSION.SDK_INT);
            result.put("servicesScanned", scanned);
            result.put("plugins", plugins);
            result.put("errors", errors);
            return result.toString();
        } catch (Exception exception) {
            JSONObject result = new JSONObject();
            try {
                result.put("hostSupported", Build.VERSION.SDK_INT >= 29);
                result.put("androidApi", Build.VERSION.SDK_INT);
                result.put("servicesScanned", scanned);
                result.put("plugins", plugins);
                result.put("errors", errors);
                result.put("scanError", exception.getClass().getSimpleName() + ": " +
                        String.valueOf(exception.getMessage()));
            } catch (JSONException ignored) {
                // JSONObject.put only fails for unsupported values; all values above are JSON primitives/containers.
            }
            return result.toString();
        }
    }

    private static String attribute(XmlResourceParser parser, String name) {
        String value = parser.getAttributeValue(null, name);
        return value == null ? "" : value;
    }

    private static String firstAttribute(XmlResourceParser parser, String... names) {
        for (String name : names) {
            String value = attribute(parser, name);
            if (!value.isEmpty()) return value;
        }
        return "";
    }

    private static void addError(JSONArray errors, ServiceInfo service, String message) throws JSONException {
        JSONObject error = new JSONObject();
        error.put("packageName", service.packageName);
        error.put("serviceName", service.name);
        error.put("message", message);
        errors.put(error);
    }
}
