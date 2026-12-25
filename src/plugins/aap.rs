//! Android Audio Plugins discovery catalogue.
//!
//! This catalogue contains Android PackageManager metadata only. It does not bind, instantiate, or process plugins.
//! Entries remain separate from desktop CLAP/VST records until the AAP host lifecycle is implemented.

use std::sync::{Mutex, OnceLock};

#[derive(Clone, Debug, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AapPlugin {
    pub package_name: String,
    pub service_name: String,
    pub service_label: String,
    pub plugin_id: String,
    pub name: String,
    pub vendor: String,
    pub version: String,
    pub category: String,
    pub library: String,
    pub entrypoint: String,
    pub icon: String,
}

#[derive(Clone, Debug, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AapPluginDiscoveryError {
    pub package_name: String,
    pub service_name: String,
    pub message: String,
}

#[derive(Clone, Debug, serde::Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AapPluginCatalog {
    pub host_supported: bool,
    pub android_api: u32,
    pub services_scanned: usize,
    pub plugins: Vec<AapPlugin>,
    pub errors: Vec<AapPluginDiscoveryError>,
    #[serde(default)]
    pub scan_error: Option<String>,
}

static CATALOG: OnceLock<Mutex<Option<Result<AapPluginCatalog, String>>>> = OnceLock::new();

fn slot() -> &'static Mutex<Option<Result<AapPluginCatalog, String>>> {
    CATALOG.get_or_init(|| Mutex::new(None))
}

/// Scan installed AAP V4 services on Android. Call after NativeActivity is available.
#[cfg(target_os = "android")]
pub fn refresh_catalog() -> Result<AapPluginCatalog, String> {
    let result = crate::android::aap_plugin_catalog();
    *slot().lock().unwrap_or_else(|error| error.into_inner()) = Some(result.clone());
    result
}

/// Returns the latest metadata scan, if one has been performed.
pub fn catalog() -> Option<Result<AapPluginCatalog, String>> {
    slot().lock().unwrap_or_else(|error| error.into_inner()).clone()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_empty_android_catalog() {
        let json = r#"{
            "hostSupported": true,
            "androidApi": 35,
            "servicesScanned": 0,
            "plugins": [],
            "errors": []
        }"#;
        let catalog: AapPluginCatalog = serde_json::from_str(json).unwrap();
        assert!(catalog.host_supported);
        assert_eq!(catalog.android_api, 35);
        assert!(catalog.plugins.is_empty());
        assert!(catalog.scan_error.is_none());
    }

    #[test]
    fn parses_aap_v4_plugin_metadata() {
        let json = r#"{
            "hostSupported": true,
            "androidApi": 35,
            "servicesScanned": 1,
            "plugins": [{
                "packageName": "org.example.synth",
                "serviceName": "org.androidaudioplugin.AudioPluginService",
                "serviceLabel": "Example Synth",
                "pluginId": "urn:example:synth",
                "name": "Example Synth",
                "vendor": "Example",
                "version": "1.2",
                "category": "Instrument",
                "library": "libexamplesynth.so",
                "entrypoint": "",
                "icon": ""
            }],
            "errors": []
        }"#;
        let catalog: AapPluginCatalog = serde_json::from_str(json).unwrap();
        assert_eq!(catalog.services_scanned, 1);
        assert_eq!(catalog.plugins[0].plugin_id, "urn:example:synth");
        assert_eq!(catalog.plugins[0].library, "libexamplesynth.so");
        assert_eq!(catalog.plugins[0].category, "Instrument");
    }
}
