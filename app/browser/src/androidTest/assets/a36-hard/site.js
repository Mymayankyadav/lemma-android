const scene = new URL(location.href).searchParams.get('scene');
const main = document.querySelector('main');
const task = {
  div() {
    main.innerHTML = '<div data-action="route"><span>Garden route</span></div>';
    main.addEventListener('click', event => {
      if (event.target.closest('[data-action="route"]')) done();
    });
  },
  shadow() {
    // The page map publishes a closed tree only below a custom element.
    const host = document.createElement('trail-timetable');
    main.append(host);
    const root = host.attachShadow({mode: 'closed'});
    const button = document.createElement('button');
    button.textContent = 'Show timetable';
    button.onclick = done;
    root.append(button);
  },
  booking() {
    const frame = document.createElement('iframe');
    const secondOrigin = document.querySelector('meta[name=booking-origin]')?.content;
    const other = new URL(secondOrigin || './booking.html', location.href);
    // Instrumentation has a second HTTPS server. The standalone walk uses two loopback names.
    if (!secondOrigin) other.hostname = location.hostname === 'localhost' ? '127.0.0.1' : 'localhost';
    frame.title = 'Dock availability';
    frame.src = other.href;
    window.addEventListener('message', event => {
      if (event.origin === other.origin && event.source === frame.contentWindow && event.data === 'dock:selected') done();
    });
    main.append(frame);
  },
  // This page is read after the nine effects. It never performs an action or sets a DONE marker.
  semantics() {
    main.innerHTML = `
      <table><caption>Harbour hours</caption><tbody><tr><td><span>North pier</span></td><td>Morning</td></tr></tbody></table>
      <figure><figcaption>Route overview</figcaption></figure>
      <label for="route">Route number</label>
      <input id="route" type="text" value="FixturePlain721">
      <label>Return trip <input type="checkbox"></label>
      <label for="booking">Reservation code</label>
      <input id="booking" type="password" value="FixtureMasked976">
    `;
  },
  canvas() {
    const canvas = document.createElement('canvas');
    canvas.width = 360;
    canvas.height = 120;
    const context = canvas.getContext('2d');
    context.fillStyle = '#1c5948';
    context.fillRect(60, 24, 240, 72);
    context.fillStyle = 'white';
    context.font = '20px sans-serif';
    context.fillText('Show map', 128, 65);
    canvas.onclick = event => {
      const x = 360 * event.offsetX / canvas.clientWidth;
      const y = 120 * event.offsetY / canvas.clientHeight;
      if (x >= 60 && x < 300 && y >= 24 && y < 96) done();
    };
    main.append(canvas);
  },
  slider() {
    main.innerHTML = '<label>Distance<input type="range" min="0" max="100" value="10"></label>';
    main.querySelector('input').oninput = event => { if (event.target.valueAsNumber >= 75) done(); };
  },
  search() {
    main.innerHTML = '<label>Find a trail<input type="search"></label>';
    main.querySelector('input').onkeydown = event => {
      if (event.key === 'Enter' && event.target.value === 'waterfall') done();
    };
  },
  cookies() {
    main.innerHTML = '<aside id="cookies">Trail guide cookies <button>Reject optional cookies</button></aside>';
    main.querySelector('button').onclick = () => { main.replaceChildren(); done(); };
  },
  nested() {
    // The page map withholds the drawn face of a native button in an inner scroller, so this one has a declared name.
    main.innerHTML = '<div id="nested"><p style="height:340px">Scroll this itinerary</p><button aria-label="Show last stop">Show last stop</button></div>';
    main.querySelector('button').onclick = () => { if (main.firstChild.scrollTop > 0) done(); };
  },
  infinite() {
    const append = () => {
      for (let i = 0; i < 24; i++) {
        const row = document.createElement('p');
        row.textContent = 'Trail ' + (main.children.length + 1);
        main.append(row);
      }
    };
    append();
    // The list ends after its second load. The marker follows the last row, because text over other text is withheld.
    document.querySelector('#result').style.position = 'static';
    addEventListener('scroll', () => {
      if (main.children.length >= 72 ||
          window.innerHeight + scrollY < document.documentElement.scrollHeight - 60) return;
      append();
      if (main.children.length >= 72) done();
    });
  },
};
function done() {
  document.querySelector('#result').textContent = 'A36-DONE-' + scene;
}
if (Object.hasOwn(task, scene)) {
  task[scene]();
  document.querySelector('#ready').textContent = 'A36-READY-' + scene;
}
