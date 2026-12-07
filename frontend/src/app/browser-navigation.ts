import { InjectionToken } from '@angular/core';

export interface BrowserNavigation {
  assign(url: string): void;
}

export const BROWSER_NAVIGATION = new InjectionToken<BrowserNavigation>('BROWSER_NAVIGATION', {
  providedIn: 'root',
  factory: () => ({ assign: (url: string) => window.location.assign(url) })
});
