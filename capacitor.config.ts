import type { CapacitorConfig } from '@capacitor/cli';
const config: CapacitorConfig = {
  appId: 'cc.fishese.photometadataeditor',
  appName: 'Photo Metadata Editor',
  webDir: 'dist',
  // Bridge debug logging includes full plugin responses such as imported session records.
  loggingBehavior: 'none',
};
export default config;
