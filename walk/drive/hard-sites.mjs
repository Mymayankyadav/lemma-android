// A scripted Claude uses only the two public browser tools. The harness supplies the
// live session and a visual locator over the masked JPEG, never raw DOM access.
export const scenes = ['div', 'shadow', 'booking', 'canvas', 'slider', 'search', 'cookies', 'nested', 'infinite'];

export async function driveHardSites({origin, session, read, act, locate}) {
  const snapshot = () => read({op: 'snapshot', session, scope: 'viewport', from: 0});
  async function run(...steps) {
    const answer = await act({session, steps});
    if (answer.results?.length !== steps.length || answer.results.some(row => row.outcome !== 'applied')) {
      throw new Error('A36 Drive refused or interrupted a fixture step');
    }
  }
  const click = async label => {
    const control = (await snapshot()).targets.find(target => target.label === label);
    if (!control) throw new Error('Missing Drive target ' + label);
    await run({click: control.target_ref});
  };
  async function point(action, label) {
    const image = await read({op: 'screenshot', session, marks: true});
    const coordinates = await locate(image, label);
    await run({[action]: {screenshot: image.screenshot, ...coordinates}});
  }
  for (const scene of scenes) {
    await run({go: origin + '/a36-hard/index.html?scene=' + scene});
    const initial = await snapshot();
    if (!initial.text.some(({s}) => s.includes('A36-READY-' + scene))) throw new Error('Fixture unavailable ' + scene);
    switch (scene) {
      case 'div': await click('Garden route'); break;
      case 'shadow': await click('Show timetable'); break;
      case 'booking': await click('Choose North dock'); break;
      case 'canvas': await point('tap', 'Show map'); break;
      case 'slider': await point('drag', 'Distance from 10 to 90 percent'); break;
      case 'search': {
        const field = initial.targets.find(target => target.kind === 'field');
        if (!field) throw new Error('Missing search field');
        await run({type: field.target_ref, text: 'waterfall'}, {key: 'Enter'});
        break;
      }
      case 'cookies': await click('Reject optional cookies'); break;
      case 'nested':
        await point('scroll_at', 'Scroll this itinerary down 400 pixels');
        await click('Show last stop');
        break;
      case 'infinite':
        for (let i = 0; i < 12; ++i) {
          if ((await snapshot()).text.some(({s}) => s.includes('A36-DONE-infinite'))) break;
          await run({scroll: 'down'});
        }
        break;
    }
    if (!(await snapshot()).text.some(({s}) => s.includes('A36-DONE-' + scene))) throw new Error('No effect ' + scene);
  }
}
