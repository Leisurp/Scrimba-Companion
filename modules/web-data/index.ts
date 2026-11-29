import { requireOptionalNativeModule } from 'expo';

/**
 * - `on`: Scrimba's code runner can run in the app's WebView.
 * - `unsupported`: Android System WebView older than 156; running code needs the browser.
 * - `not-needed`: iOS, where WKWebView handles isolation (or not) by itself.
 * - `no-profile`, `error`: the WebView API failed; running code needs the browser.
 */
export type CodeRunnerStatus = 'on' | 'unsupported' | 'not-needed' | 'no-profile' | 'error';

interface WebDataNative {
  /** Removes all cookies and website data (storage, IndexedDB, caches) of the app's WebViews. */
  clearAll(): Promise<boolean>;
  /** Lets Scrimba's code runner work in the WebView where possible. Call before loading Scrimba. */
  enableCodeRunner(): Promise<CodeRunnerStatus>;
}

/** Null where the native module isn't built in (tests, Expo Go). */
export const WebData = requireOptionalNativeModule<WebDataNative>('WebDataModule');
