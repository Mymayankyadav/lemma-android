export default {
  configFile: false,
  publicDir: false,
  build: {
    lib: {entry: 'pad-fixture.ts', name: 'PadSaveFixture', formats: ['iife'], fileName: () => 'pad-fixture.js'},
    minify: false,
    sourcemap: false,
  },
};
