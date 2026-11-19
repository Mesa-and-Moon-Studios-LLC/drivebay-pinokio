<?php

/**
 * Public edition summary shown by api/license.php?action=plans and the upgrade page.
 *
 * Device caps are a single pool: any mix of PCs, Macs, Linux machines and phones.
 * Prices here are the published rates. config.json may override "prices" or "checkout".
 * Buy buttons stay off until Aaron sets checkout.enabled.
 */
function drivebay_license_default_prices() {
    return [
        'pro' => [
            'monthly' => 4.99,
            'yearly' => 49,
            'currency' => 'USD',
            'display' => '$4.99 a month or $49 a year',
        ],
        'elite' => [
            'monthly' => 9.99,
            'yearly' => 99,
            'currency' => 'USD',
            'display' => '$9.99 a month or $99 a year',
        ],
        'enterprise' => [
            'currency' => 'USD',
            'display' => '$400 first year (up to 25 devices), then about $80 a year',
            'tiers' => [
                ['devices' => 25, 'firstYear' => 400, 'maintenanceYearly' => 80],
                ['devices' => 100, 'firstYear' => 1200, 'maintenanceYearly' => 240],
                ['devices' => 250, 'firstYear' => 2500, 'maintenanceYearly' => 500],
            ],
            'extraBlock' => ['devices' => 25, 'price' => 300],
            'quoteAbove' => 250,
        ],
    ];
}

function drivebay_license_plans($ctx) {
    $defaults = drivebay_license_default_prices();
    $prices = isset($ctx['config']['prices']) && is_array($ctx['config']['prices']) ? $ctx['config']['prices'] : $defaults;
    $checkout = isset($ctx['config']['checkout']) && is_array($ctx['config']['checkout']) ? $ctx['config']['checkout'] : [];
    return [
        'editions' => [
            ['id' => 'free', 'name' => 'Free', 'seats' => null, 'features' => [
                'Link all your own machines',
                'Tailscale and LAN access',
                'WebDAV mounts and the phone as a drive',
                'Up to 3 shared folders for other people',
            ]],
            ['id' => 'pro', 'name' => 'Pro', 'seats' => 3, 'usage' => 'personal_or_household', 'features' => [
                'Everything in Free',
                'Remote access from a trusted device, with a timer',
                'Read-only or read-and-write remote access',
                'Public access over your own port forward',
                'Up to 3 devices, any mix of computers and phones',
                'Up to 25 shared folders',
                'For personal or household use',
                'Updates included while your plan is active',
            ]],
            ['id' => 'elite', 'name' => 'Elite', 'seats' => 15, 'usage' => 'personal_or_household', 'features' => [
                'Everything in Pro',
                'Remote sessions up to 24 hours',
                'Unlimited shared folders',
                'Up to 15 devices, any mix of computers and phones',
                'Priority support',
                'For personal or household use',
                'Updates included while your plan is active',
            ]],
            ['id' => 'enterprise', 'name' => 'Enterprise', 'seats' => 25, 'usage' => 'business', 'features' => [
                'Self-hosted on your own servers, or ask us to host it',
                'Offline license file for air-gapped networks',
                'Up to 25 devices to start, any mix; larger tiers available',
                '$400 for the first year, all updates included, then about $80 a year for maintenance',
                'If maintenance lapses, the installed version keeps working',
                'Extra blocks of 25 devices about $300, or a quote for more than 250',
                'For businesses',
            ]],
        ],
        'prices' => $prices,
        'hostedAddon' => [
            'available' => true,
            'contact' => 'projects@mesaandmoon.com',
            'fromMonthly' => 49,
            'note' => 'A dedicated Firebase project and DriveBay server, from $49 a month plus your hosting costs passed through.',
        ],
        'contact' => 'projects@mesaandmoon.com',
        // Checkout links are handed out only when Aaron flips checkout.enabled on. Until then the page shows disabled buttons.
        'checkout' => [
            'provider' => isset($checkout['provider']) ? $checkout['provider'] : 'none',
            'enabled' => !empty($checkout['enabled']),
            'links' => (!empty($checkout['enabled']) && isset($checkout['links']) && is_array($checkout['links'])) ? $checkout['links'] : new stdClass(),
        ],
    ];
}
