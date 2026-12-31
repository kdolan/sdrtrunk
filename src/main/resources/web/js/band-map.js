// Map of the band on the Signals page: a bar for each signal, taller when it's stronger.  Pointing at a bar names the
// signal, a click opens it, and dragging zooms in.
import {el} from './format.js';
import {FULL_STRENGTH_DB, codeName, mainUser, megahertz, name, protocolName} from './signal-format.js';

const SVG = 'http://www.w3.org/2000/svg';
const HEIGHT = 130;
const PLOT = HEIGHT - 20;
const REACH = 14;
const MINIMUM_SPAN_HZ = 25e3;
const STEPS = [0.01, 0.02, 0.05, 0.1, 0.2, 0.5, 1, 2, 5, 10, 20, 50, 100, 200];

function svg(tag, attributes, ...children) {
  const element = document.createElementNS(SVG, tag);
  for (const [key, value] of Object.entries(attributes)) {
    element.setAttribute(key, value);
  }
  element.append(...children);
  return element;
}

export function bandMap({onZoom, onOpen}) {
  const plot = el('div', {class: 'band-map'});
  const caption = el('span', {class: 'note'});
  const reset = el('button', {type: 'button', class: 'secondary small', text: 'Show whole band', hidden: true,
    onclick: () => onZoom(null)});
  const tooltip = el('div', {class: 'band-tooltip', hidden: true});
  const element = el('div', {class: 'band'}, el('div', {class: 'band-head'}, el('strong', {text: 'The band'}), caption,
    el('span', {class: 'spacer'}), reset), plot, tooltip);
  let last = null;
  let scale = null;
  let dragStart = null;
  let selection = null;

  // signals: all of them, matching: the set that the filters keep, range: [low, high] in Hertz or null, open: id
  function draw(signals, matching, range, open) {
    last = [signals, matching, range, open];
    const width = plot.clientWidth || 900;
    const frequencies = signals.map((signal) => signal.frequency);
    const whole = frequencies.length ? [Math.floor(Math.min(...frequencies) / 1e6) * 1e6,
      Math.ceil((Math.max(...frequencies) + 1) / 1e6) * 1e6] : [150e6, 162e6];
    const [low, high] = range || whole;
    const x = (frequency) => (frequency - low) / (high - low) * width;
    const visible = signals.filter((signal) => signal.frequency >= low && signal.frequency <= high)
      .sort((a, b) => matching.has(a) - matching.has(b) || (a.quality === 'RELIABLE') - (b.quality === 'RELIABLE'));
    scale = {low, high, width, x, targets: visible.filter((signal) => matching.has(signal))};
    const span = (high - low) / 1e6;
    const chart = svg('svg', {width, height: HEIGHT, role: 'img', 'aria-label': scale.targets.length +
      ' signals from ' + (low / 1e6).toFixed(2) + ' to ' + (high / 1e6).toFixed(2) +
      ' megahertz, by strength.  The list has the same signals.'});
    const step = STEPS.find((value) => span / value <= width / 60) || STEPS.at(-1);
    for (let index = Math.ceil(low / 1e6 / step - 1e-6); index * step <= high / 1e6 + 1e-9; index++) {
      const position = x(index * step * 1e6);
      chart.append(svg('line', {x1: position, x2: position, y1: 0, y2: PLOT, class: 'band-grid'}),
        svg('text', {x: Math.min(width - 16, Math.max(16, position)), y: HEIGHT - 5, class: 'band-label'},
          Number((index * step).toFixed(3)).toString()));
    }
    const thickness = Math.min(6, Math.max(2, width / span / 160));
    for (const signal of visible) {
      const height = Math.max(4, Math.min(1, (signal.peakSnrDb ?? 0) / FULL_STRENGTH_DB) * (PLOT - 4));
      chart.append(svg('rect', {x: x(signal.frequency) - thickness / 2, y: PLOT - height, width: thickness, height,
        rx: 1, class: 'band-bar' + (matching.has(signal) ? ' on' : '') +
          (signal.quality === 'RELIABLE' ? '' : ' uncertain') + (open === signal.id ? ' open' : '')}));
    }
    chart.append(svg('line', {x1: 0, x2: width, y1: PLOT, y2: PLOT, class: 'band-axis'}));
    plot.replaceChildren(chart);
    reset.hidden = !range;
    caption.textContent = range ? (low / 1e6).toFixed(2) + ' to ' + (high / 1e6).toFixed(2) + ' MHz' :
      'Taller is stronger.  ' + (matchMedia('(pointer: coarse)').matches ? 'Tap a bar to open it.' : 'Drag across it to zoom in.');
  }

  function nearest(event) {
    const position = event.clientX - plot.getBoundingClientRect().left;
    let best = null;
    let distance = REACH;
    for (const signal of scale?.targets || []) {
      const away = Math.abs(scale.x(signal.frequency) - position);
      if (away < distance) {
        best = signal;
        distance = away;
      }
    }
    return best;
  }

  function point(signal) {
    tooltip.hidden = !signal;
    plot.classList.toggle('pointing', Boolean(signal));
    if (!signal) {
      return;
    }
    const user = mainUser(signal);
    tooltip.replaceChildren(el('strong', {text: megahertz(signal.frequency) + ' MHz'}), el('div', {text: name(signal)}),
      el('div', {class: 'note', text: [user && protocolName(user), codeName(user?.code),
        signal.peakSnrDb === null ? null : Math.round(signal.peakSnrDb) + ' dB'].filter(Boolean).join(' · ')}));
    const left = scale.x(signal.frequency) - tooltip.offsetWidth / 2;
    tooltip.style.left = Math.max(0, Math.min(scale.width - tooltip.offsetWidth, left)) + 'px';
  }

  const positionOf = (event) => Math.max(0, Math.min(scale.width, event.clientX - plot.getBoundingClientRect().left));

  function endDrag() {
    dragStart = null;
    selection?.remove();
    selection = null;
  }

  plot.addEventListener('pointerdown', (event) => {
    if (event.pointerType === 'mouse' && event.button === 0 && scale) {
      dragStart = positionOf(event);
      plot.setPointerCapture(event.pointerId);
    }
  });
  plot.addEventListener('pointermove', (event) => {
    if (!scale) {
      return;
    }
    const position = positionOf(event);
    if (dragStart === null || !selection && Math.abs(position - dragStart) <= 4) {
      point(nearest(event));
      return;
    }
    if (!selection) {
      selection = el('div', {class: 'band-selection'});
      plot.append(selection);
      point(null);
    }
    selection.style.left = Math.min(position, dragStart) + 'px';
    selection.style.width = Math.abs(position - dragStart) + 'px';
  });
  plot.addEventListener('pointerup', (event) => {
    const start = dragStart;
    const dragged = Boolean(selection);
    endDrag();
    if (dragged) {
      const ends = [start, positionOf(event)].sort((a, b) => a - b)
        .map((position) => scale.low + position / scale.width * (scale.high - scale.low));
      if (ends[1] - ends[0] >= MINIMUM_SPAN_HZ) {
        onZoom(ends);
      }
      return;
    }
    const signal = nearest(event);
    if (signal) {
      onOpen(signal.id);
    }
  });
  plot.addEventListener('pointercancel', endDrag);
  plot.addEventListener('pointerleave', () => point(null));

  const resized = new ResizeObserver(() => {
    if (last && Math.abs(plot.clientWidth - scale.width) > 1) {
      draw(...last);
    }
  });
  resized.observe(plot);
  return {element, draw, dispose: () => resized.disconnect()};
}
