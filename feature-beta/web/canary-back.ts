import { backStep, closeTopLayer, hasOpenLayer } from './links';
import { topLayerOwnsHistory } from '../ui/v7/layers';

/** Return true only when Android should background the task. Navigation stays inside Core's router. */
export function installCanaryBack(readRoute: () => string, goBack: () => void, openToday: () => void) {
  Object.assign(window, {
    lemmaCanaryBack(canGoBack: boolean) {
      const layerOpen = hasOpenLayer() && !(canGoBack && topLayerOwnsHistory());
      const step = backStep({ layerOpen, route: readRoute(), canGoBack });
      if (step === 'close-layer') closeTopLayer();
      else if (step === 'history-back') goBack();
      else if (step === 'home') openToday();
      return step === 'minimise';
    },
  });
}
