package io.nekohasekai.sfa.constant

object SettingsKey {
    const val SELECTED_PROFILE = "selected_profile"
    const val SERVICE_MODE = "service_mode"
    const val CHECK_UPDATE_ENABLED = "check_update_enabled"
    const val UPDATE_CHECK_PROMPTED = "update_check_prompted"
    const val UPDATE_SOURCE = "update_source"
    const val UPDATE_TRACK = "update_track"
    const val GITHUB_TOKEN = "github_token"
    const val FDROID_MIRROR_URL = "fdroid_mirror_url"
    const val FDROID_CUSTOM_MIRRORS = "fdroid_custom_mirrors"
    const val SILENT_INSTALL_ENABLED = "silent_install_enabled"
    const val SILENT_INSTALL_METHOD = "silent_install_method"
    const val AUTO_UPDATE_ENABLED = "auto_update_enabled"
    const val DYNAMIC_NOTIFICATION = "dynamic_notification"
    const val DISABLE_DEPRECATED_WARNINGS = "disable_deprecated_warnings"
    const val EXCLUDE_FROM_RECENTS = "exclude_from_recents"

    const val AUTO_REDIRECT = "auto_redirect"
    const val PER_APP_PROXY_ENABLED = "per_app_proxy_enabled"
    const val PER_APP_PROXY_MODE = "per_app_proxy_mode"
    const val PER_APP_PROXY_LIST = "per_app_proxy_list"
    const val PER_APP_PROXY_MANAGED_MODE = "per_app_proxy_managed_mode"
    const val PER_APP_PROXY_MANAGED_LIST = "per_app_proxy_managed_list"
    const val PER_APP_PROXY_PACKAGE_QUERY_MODE = "per_app_proxy_package_query_mode"

    const val ALLOW_BYPASS = "allow_bypass"
    const val SYSTEM_PROXY_ENABLED = "system_proxy_enabled"

    // NaraBox Run Mode & TUN / Override P0 Settings
    const val RUN_MODE = "run_mode"
    const val CORE_LOG_LEVEL = "core_log_level"
    const val TUN_INTERFACE_NAME = "tun_interface_name"
    const val TUN_ADDRESSES = "tun_addresses"
    const val TUN_ADDRESSES_ORDERED = "tun_addresses_ordered"
    const val TUN_MTU = "tun_mtu"
    const val TUN_IPV6_ENABLED = "tun_ipv6_enabled"
    const val TUN_STRICT_ROUTE = "tun_strict_route"
    const val TUN_BYPASS_PRIVATE_NETWORK = "tun_bypass_private_network"
    const val TUN_DNS_MODE = "tun_dns_mode"
    const val TUN_DNS_ADDRESSES = "tun_dns_addresses"
    const val TUN_DNS_ADDRESSES_ORDERED = "tun_dns_addresses_ordered"
    const val TUN_ROUTE_ADDRESSES = "tun_route_addresses"
    const val TUN_ROUTE_ADDRESSES_ORDERED = "tun_route_addresses_ordered"
    const val TUN_ROUTE_EXCLUDE_ADDRESSES = "tun_route_exclude_addresses"
    const val TUN_ROUTE_EXCLUDE_ADDRESSES_ORDERED = "tun_route_exclude_addresses_ordered"
    const val TUN_AUTO_REDIRECT = "tun_auto_redirect"
    const val TUN_ROOT_LOCAL_PROXY = "tun_root_local_proxy"
    const val TUN_OVERRIDE_ANDROID_VPN = "tun_override_android_vpn"
    const val TUN_ROOT_PROCESS_POLICY = "tun_root_process_policy"
    const val TUN_INTERFACE_FILTER_MODE = "tun_interface_filter_mode"
    const val TUN_SHARED_INTERFACES = "tun_shared_interfaces"
    const val TUN_EXCLUDE_INTERFACES = "tun_exclude_interfaces"
    const val TUN_BYPASS_RULE_SET_TAGS = "tun_bypass_rule_set_tags"
    const val TUN_ROUTE_RULE_SET_TAGS = "tun_route_rule_set_tags"
    const val DISABLE_ALL_OVERRIDES = "disable_all_overrides"
    const val CUSTOM_USER_AGENT = "custom_user_agent"
    const val ROOT_BOOT_SCRIPT_ENABLED = "root_boot_script_enabled"

    // NaraBox Network Performance Tuning (P1 & P2)
    const val TUN_STACK = "tun_stack"
    const val TUN_MULTI_QUEUE = "tun_multi_queue"
    const val TUN_ROOT_BYPASS_DIRECT = "tun_root_bypass_direct"
    const val TUN_UDP_MAPPING = "tun_udp_mapping"
    const val TUN_UDP_FILTERING = "tun_udp_filtering"
    const val TUN_UDP_TIMEOUT = "tun_udp_timeout"
    const val TUN_UDP_NAT_MAX = "tun_udp_nat_max"
    const val TUN_APPEND_HTTP_PROXY = "tun_append_http_proxy"

    const val DNS_OPTIMISTIC_ENABLED = "dns_optimistic_enabled"
    const val DNS_OPTIMISTIC_TIMEOUT = "dns_optimistic_timeout"
    const val CACHE_STORE_DNS = "cache_store_dns"
    const val CACHE_STORE_FAKEIP = "cache_store_fakeip"
    const val DNS_REVERSE_MAPPING = "dns_reverse_mapping"
    const val DNS_CLIENT_SUBNET = "dns_client_subnet"
    const val DNS_DISABLE_CACHE = "dns_disable_cache"
    const val DNS_STRATEGY = "dns_strategy"
    const val DNS_TIMEOUT = "dns_timeout"
    const val DNS_CACHE_CAPACITY = "dns_cache_capacity"

    const val ROUTE_NETWORK_STRATEGY = "route_network_strategy"
    const val ROUTE_FALLBACK_DELAY = "route_fallback_delay"
    const val ROUTE_FIND_PROCESS = "route_find_process"
    const val ROUTE_SNIFF_MODE = "route_sniff_mode"
    const val ROUTE_SNIFF_TIMEOUT = "route_sniff_timeout"

    const val DIALER_TCP_FAST_OPEN = "dialer_tcp_fast_open"
    const val DIALER_TCP_MULTI_PATH = "dialer_tcp_multi_path"
    const val DIALER_UDP_FRAGMENT = "dialer_udp_fragment"
    const val DIALER_CONNECT_TIMEOUT = "dialer_connect_timeout"
    const val DIALER_TCP_KEEP_ALIVE_MODE = "dialer_tcp_keep_alive_mode"

    const val PRIVILEGE_SETTINGS_ENABLED = "hide_settings_enabled"
    const val PRIVILEGE_SETTINGS_LIST = "hide_settings_list"
    const val PRIVILEGE_SETTINGS_INTERFACE_RENAME_ENABLED = "hide_settings_interface_rename_enabled"
    const val PRIVILEGE_SETTINGS_INTERFACE_PREFIX = "hide_settings_interface_prefix"

    // OOM killer
    const val OOM_KILLER_ENABLED = "oom_killer_enabled"
    const val OOM_KILLER_DISABLED = "oom_killer_disabled"
    const val OOM_MEMORY_LIMIT_MB = "oom_memory_limit_mb"

    // Power report
    const val POWER_REPORT_ENABLED = "power_report_enabled"

    // dashboard
    const val DASHBOARD_ITEM_ORDER = "dashboard_item_order"
    const val DASHBOARD_DISABLED_ITEMS = "dashboard_disabled_items"

    // Remote Control
    const val ACTIVE_REMOTE_SERVER_ID = "active_remote_server_id"

    // Tailscale SSH
    const val TAILSCALE_SSH_REMEMBERED_USERNAMES = "tailscale_ssh_remembered_usernames"
    const val TAILSCALE_SSH_REMEMBERED_TERMINAL_TYPES = "tailscale_ssh_remembered_terminal_types"
    const val TAILSCALE_SSH_QUICK_CONNECT_PEERS = "tailscale_ssh_quick_connect_peers"
    const val TAILSCALE_SSH_LIGHT_THEME = "tailscale_ssh_light_theme"
    const val TAILSCALE_SSH_DARK_THEME = "tailscale_ssh_dark_theme"
    const val TAILSCALE_SSH_FONT_FAMILY = "tailscale_ssh_font_family"
    const val TAILSCALE_SSH_FONT_SIZE = "tailscale_ssh_font_size"
    const val TAILSCALE_SSH_CUSTOM_FONT_PATH = "tailscale_ssh_custom_font_path"
    const val TAILSCALE_SSH_LIGHT_CONFIG = "tailscale_ssh_light_config"
    const val TAILSCALE_SSH_DARK_CONFIG = "tailscale_ssh_dark_config"
    const val TAILSCALE_SSH_FONT_FOLLOW_THEME = "tailscale_ssh_font_follow_theme"

    // cache
    const val STARTED_BY_USER = "started_by_user"
    const val CACHED_UPDATE_INFO = "cached_update_info"
    const val CACHED_APK_PATH = "cached_apk_path"
    const val LAST_SHOWN_UPDATE_VERSION = "last_shown_update_version"
}
