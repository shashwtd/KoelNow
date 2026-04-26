import { AppRegistry } from 'react-native';
import { registerRootComponent } from 'expo';

import App from './App';
import OverlayApp from './OverlayApp';

// Main app launched from the launcher icon (MainActivity).
registerRootComponent(App);

// Overlay launched by OverlayActivity when the user invokes the assistant.
AppRegistry.registerComponent('KoelOverlay', () => OverlayApp);
