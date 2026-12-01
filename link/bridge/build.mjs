// Bundles the bridge and matter.js into one file for the APK's assets (Node 18 on the TV).
import { build } from "esbuild";

await build({
    entryPoints: ["src/main.mjs"],
    outfile: "../app/src/main/assets/bridge/main.mjs",
    bundle: true,
    platform: "node",
    format: "esm",
    target: "node18",
    minify: true,
    keepNames: true,   // matter.js looks up log formats and behaviors by name
    legalComments: "linked",
    // Optional native BLE support is not used: commissioning happens over the home network.
    external: ["@stoprocent/noble", "@stoprocent/bluetooth-hci-socket", "@abandonware/*"],
    banner: { js: "import { createRequire as __cr } from 'node:module'; const require = __cr(import.meta.url);" },
    logLevel: "info",
});
