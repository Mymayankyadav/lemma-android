import { backStep, closeTopLayer, hasOpenLayer } from './links';
import { topLayerOwnsHistory } from '../ui/v7/layers';

/** Return the native outcome. Navigation stays inside Core's router. */
export function installCanaryBack(readRoute: () => string, goBack: () => void, openToday: () => void) {
  Object.assign(window, {
    lemmaCanaryBack(canGoBack: boolean) {
      const layerOpen = hasOpenLayer() && !(canGoBack && topLayerOwnsHistory());
      const step = backStep({ layerOpen, route: readRoute(), canGoBack });
      if (step === 'close-layer') closeTopLayer();
      else if (step === 'history-back') goBack();
      else if (step === 'home') openToday();
      return step === 'minimise' ? 'background' : 'handled';
    },
  });
}
