// Signals: every signal that the signal log heard, what it is, and how that compares with Radio Reference.  Click a
// signal for its details, its activity, and to name it.
import {api} from '../api.js';
import {el, prefs, time} from '../format.js';

const REFRESH_MS = 60000;
const HOUR_MS = 3600000;
const DAY_MS = 24 * HOUR_MS;
const LISTINGS = {
  MATCH: ['Match', 'ok', 'Agrees with its Radio Reference listing'],
  PARTIAL: ['Partial match', 'warn', 'Agrees with its listing in part'],
  MISMATCH: ['Different', 'bad', 'The frequency is listed as something else'],
  LISTED: ['Listed', '', 'The frequency is listed, but the signal hasn’t been identified yet'],
  NOT_LISTED: ['Not listed', 'new', 'Radio Reference lists nothing here within 50 miles']
};
const VIEWS = [
  ['all', 'All signals', () => true],
  ['unlisted', 'Not on Radio Reference', (s) => status(s) === 'NOT_LISTED'],
  ['unmonitored', 'Listed, not monitored', (s) => !s.channels.length && status(s) && status(s) !== 'NOT_LISTED'],
  ['different', 'Differs from its listing', (s) => ['PARTIAL', 'MISMATCH'].includes(status(s))],
  ['unknown', 'Not identified yet', (s) => !s.users.length],
  ['quiet', 'Gone quiet', (s) => s.sessions > 2 && Date.now() - s.lastSeen > 3 * DAY_MS],
  ['new', 'New this week', (s) => Date.now() - s.firstSeen < 7 * DAY_MS]
];
const SORTS = {
  frequency: (a, b) => a.frequency - b.frequency,
  name: (a, b) => name(a).localeCompare(name(b)),
  lastSeen: (a, b) => b.lastSeen - a.lastSeen,
  activity: (a, b) => duty(b) - duty(a),
  strength: (a, b) => (b.peakSnrDb ?? -1) - (a.peakSnrDb ?? -1)
};

const listingOf = (signal) => signal.users.length ? signal.users[0].listing : signal.listing;
const status = (signal) => listingOf(signal)?.status;
const duty = (signal) => signal.observedMs > 0 ? signal.activeMs / signal.observedMs : 0;

function listedName(listing) {
  return listing && listing.title ? [listing.alphaTag || listing.title, listing.alphaTag &&
    listing.title !== listing.alphaTag ? listing.title : null].filter(Boolean).join(', ') : '';
}

// The user's own name, or the name in Radio Reference.  When the signal doesn't agree with its listing it may be
// someone else, so the name says only what's listed.
function name(signal) {
  const listed = listedName(listingOf(signal));
  return signal.label || (listed && status(signal) !== 'MATCH' ? 'Listed: ' + listed : listed);
}

function percent(value) {
  if (value <= 0) {
    return '';
  }
  return value < 0.001 ? '<0.1%' : (value * 100).toFixed(value < 0.1 ? 1 : 0) + '%';
}

function amount(ms) {
  const minutes = ms / 60000;
  if (minutes < 1) {
    return Math.round(ms / 1000) + ' s';
  }
  return minutes < 90 ? Math.round(minutes) + ' min' : (minutes / 60).toFixed(1) + ' h';
}

function badge(listing) {
  if (!listing) {
    return '';
  }
  const [label, kind, title] = LISTINGS[listing.status] || [listing.status, '', ''];
  return el('span', {class: 'listing ' + kind, text: label, title});
}

export function mount(container, toast, me) {
  const state = {signals: [], view: prefs.get('signals.view', 'all'), sort: prefs.get('signals.sort', 'frequency'),
    text: '', all: false, open: null, settings: null};
  let disposed = false;
  const canEdit = me.permissions.includes('playlist.write');
  const canConfigure = me.permissions.includes('config.write');

  // ---- Layout ----
  const statusLine = el('p', {class: 'note', role: 'status'});
  const settingsPanel = el('div', {hidden: true});
  const settingsButton = el('button', {type: 'button', class: 'secondary', text: 'Settings', hidden: !canConfigure,
    onclick: toggleSettings});
  const search = el('input', {type: 'search', placeholder: 'Name, frequency, NAC, tone…'});
  const viewSelect = el('select', {}, ...VIEWS.map(([value, text]) =>
    el('option', {value, text, selected: value === state.view})));
  const sortSelect = el('select', {}, ...[['frequency', 'Frequency'], ['name', 'Name'], ['lastSeen', 'Last heard'],
    ['activity', 'Most active'], ['strength', 'Strongest']].map(([value, text]) =>
    el('option', {value, text, selected: value === state.sort})));
  const allBox = el('input', {type: 'checkbox'});
  const count = el('span', {class: 'note'});
  const tbody = el('tbody');
  const empty = el('p', {class: 'note', hidden: true});

  container.append(
    el('section', {class: 'panel'}, el('h2', {}, 'Signals', settingsButton), statusLine, settingsPanel,
      el('div', {class: 'filters'}, el('label', {}, 'Show', viewSelect), el('label', {}, 'Search', search),
        el('label', {}, 'Sort by', sortSelect),
        el('label', {class: 'check', title: 'Detections heard only once or twice, which may be noise, and signals ' +
          'that you hid'}, allBox, ' Include possible noise and hidden'))),
    el('section', {class: 'panel'}, el('div', {class: 'pager'}, count), empty,
      el('div', {class: 'table-wrap'}, el('table', {class: 'grid signals'},
        el('thead', {}, el('tr', {}, el('th', {class: 'num', text: 'Frequency'}), el('th', {text: 'Name'}),
          el('th', {text: 'Radio Reference'}), el('th', {text: 'Signal'}), el('th', {text: 'Monitored'}),
          el('th', {class: 'num', text: 'On air', title: 'Share of the time listened that it was on the air'}),
          el('th', {class: 'num', text: 'Strength'}), el('th', {text: 'Last heard'}))), tbody))));

  viewSelect.addEventListener('change', () => {
    state.view = viewSelect.value;
    prefs.set('signals.view', state.view);
    draw();
  });
  sortSelect.addEventListener('change', () => {
    state.sort = sortSelect.value;
    prefs.set('signals.sort', state.sort);
    draw();
  });
  search.addEventListener('input', () => {
    state.text = search.value.trim().toLowerCase();
    draw();
  });
  allBox.addEventListener('change', () => {
    state.all = allBox.checked;
    load();
  });

  // ---- Data ----
  async function load() {
    try {
      const [page, current] = await Promise.all([api('GET', '/signals' + (state.all ? '?all=true' : '')),
        api('GET', '/signals/status')]);
      if (disposed) {
        return;
      }
      state.signals = page.signals;
      showStatus(current);
      draw();
    } catch (e) {
      toast(e.message, true);
    }
  }

  function showStatus(current) {
    const texts = {
      OFF: 'The signal log is off.' + (canConfigure ? '  Choose a tuner in Settings to start it.' : ''),
      WAITING: 'Waiting: ' + (current.message || 'starting'),
      RUNNING: current.message ? 'Paused so that the channels being decoded come first: ' + current.message + '.' :
        'Listening with ' + current.tuner + ' since ' + time(current.since) + '.'
    };
    statusLine.textContent = texts[current.state] + (current.state !== 'OFF' && !current.referenceAvailable ?
      '  Radio Reference isn’t available, so signals can’t be compared with it.' : '');
    statusLine.className = current.state === 'WAITING' || current.message ? 'warning' : 'note';
  }

  function searchText(signal) {
    const listing = listingOf(signal);
    return [(signal.frequency / 1e6).toFixed(5), name(signal), signal.notes, listing?.source, ...signal.channels,
      ...signal.users.flatMap((user) => [user.protocol, user.code, user.vendors, user.listing?.title,
        user.listing?.alphaTag])].filter(Boolean).join(' ').toLowerCase();
  }

  // ---- Table ----
  function draw() {
    const filter = (VIEWS.find(([value]) => value === state.view) || VIEWS[0])[2];
    const signals = state.signals.filter((signal) => filter(signal) &&
      (!state.text || searchText(signal).includes(state.text))).sort(SORTS[state.sort] || SORTS.frequency);
    count.textContent = signals.length + (signals.length === state.signals.length ? '' : ' of ' +
      state.signals.length) + ' signal' + (state.signals.length === 1 ? '' : 's');
    empty.hidden = signals.length > 0;
    empty.textContent = state.signals.length ? 'No signals match.' :
      'Nothing heard yet.  Signals show here after they’re heard a few times.';
    // A refresh leaves an open signal alone, so it doesn't undo what the user is typing
    const detail = tbody.querySelector('tr.signal-detail');
    tbody.replaceChildren();
    for (const signal of signals) {
      const row = signalRow(signal);
      tbody.append(row);
      if (state.open === signal.id && detail) {
        row.classList.add('selected');
        row.querySelector('button').setAttribute('aria-expanded', 'true');
        tbody.append(detail);
      }
    }
  }

  function signalRow(signal) {
    const user = signal.users[0];
    const others = signal.users.length > 1 ? ' +' + (signal.users.length - 1) : '';
    const row = el('tr', {class: signal.ignored ? 'ignored' : signal.confirmed ? null : 'unconfirmed'},
      el('td', {class: 'num nowrap'}, el('button', {type: 'button', class: 'link', 'aria-expanded': 'false',
        text: (signal.frequency / 1e6).toFixed(4)})),
      el('td', {class: !signal.label && status(signal) !== 'MATCH' ? 'note' : null, text: name(signal)}),
      el('td', {}, badge(listingOf(signal))),
      el('td', {text: user ? [user.protocol, user.code].filter(Boolean).join(' · ') + others : 'Unknown',
        title: others ? signal.users.length + ' users of this frequency' : null}),
      el('td', {text: signal.channels.join(', ')}),
      el('td', {class: 'num nowrap', text: percent(duty(signal))}),
      el('td', {class: 'num nowrap', text: signal.peakSnrDb === null ? '' : Math.round(signal.peakSnrDb) + ' dB'}),
      el('td', {class: 'nowrap', text: time(signal.lastSeen)}));
    row.addEventListener('click', () => toggle(signal, row));
    return row;
  }

  async function toggle(signal, row) {
    const opened = state.open === signal.id;
    tbody.querySelector('tr.signal-detail')?.remove();
    tbody.querySelectorAll('tr.selected').forEach((other) => {
      other.classList.remove('selected');
      other.querySelector('button').setAttribute('aria-expanded', 'false');
    });
    state.open = null;
    if (opened) {
      return;
    }
    state.open = signal.id;
    row.classList.add('selected');
    row.querySelector('button').setAttribute('aria-expanded', 'true');
    try {
      const full = await api('GET', '/signals/' + signal.id);
      if (!disposed && state.open === signal.id && row.isConnected) {
        row.after(detailRow(full));
      }
    } catch (e) {
      state.open = null;
      row.classList.remove('selected');
      toast(e.message, true);
    }
  }

  // ---- One signal ----
  function detailRow(signal) {
    const facts = [
      ['On air', amount(signal.activeMs) + ' of ' + amount(signal.observedMs) + ' listened'],
      ['First heard', new Date(signal.firstSeen).toLocaleString()],
      ['Last heard', new Date(signal.lastSeen).toLocaleString()],
      ['Width', signal.bandwidth ? (signal.bandwidth / 1000).toFixed(1) + ' kHz' : ''],
      ['Monitored by', signal.channels.join(', ')]
    ].filter(([, value]) => value);
    return el('tr', {class: 'signal-detail'}, el('td', {colspan: '8'},
      el('div', {class: 'signal-columns'},
        el('div', {}, definitions(facts), ...(signal.users.length ? signal.users.map(userBlock) :
          [listingBlock(signal.listing)])),
        el('div', {}, activityChart(signal), canEdit ? annotationForm(signal) :
          signal.notes ? el('p', {text: signal.notes}) : null))));
  }

  function definitions(items) {
    return el('dl', {}, ...items.flatMap(([label, value]) => [el('dt', {text: label}), el('dd', {text: value})]));
  }

  function userBlock(user) {
    const facts = [
      ['Type', user.channelType], ['Vendor', user.vendors], ['Signaling', user.signaling.join(', ')],
      ...Object.entries(user.details),
      ['Identified', user.times + (user.times === 1 ? ' time' : ' times') + ', last ' + time(user.lastSeen)]
    ].filter(([, value]) => value);
    return el('div', {class: 'signal-user'},
      el('h3', {text: [user.protocol, user.code].filter(Boolean).join(' · ')}), listingBlock(user.listing),
      definitions(facts));
  }

  function listingBlock(listing) {
    if (!listing) {
      return null;
    }
    const lines = [
      [listing.title, listing.alphaTag && listing.alphaTag !== listing.title ? '(' + listing.alphaTag + ')' : null]
        .filter(Boolean).join(' '),
      [listing.mode, listing.use, listing.tone].filter(Boolean).join(' · '),
      [listing.source, listing.distanceKm === null ? null : Math.round(listing.distanceKm * 0.621371) + ' miles away']
        .filter(Boolean).join(' · '),
      listing.agreements.length ? 'Agrees: ' + listing.agreements.join('; ') : null,
      listing.differences.length ? 'Differs: ' + listing.differences.join('; ') : null
    ].filter(Boolean);
    return el('div', {class: 'signal-listing'}, badge(listing), ...lines.map((text) => el('div', {text})));
  }

  // Time on the air by hour of the day over the last 30 days
  function activityChart(signal) {
    const hours = Array(24).fill(0);
    for (const hour of signal.activity || []) {
      hours[new Date(hour.start).getHours()] += hour.activeMs;
    }
    const most = Math.max(...hours);
    if (!most) {
      return el('p', {class: 'note', text: 'No activity in the last 30 days.'});
    }
    const busiest = hours.indexOf(most);
    const label = (hour) => String(hour).padStart(2, '0') + ':00';
    return el('figure', {class: 'signal-hours'},
      el('div', {class: 'bars', role: 'img', 'aria-label': 'Time on the air by hour of the day.  Busiest at ' +
        label(busiest) + '.'}, ...hours.map((value, hour) => {
        const bar = el('span', {title: label(hour) + ': ' + amount(value)});
        bar.style.height = (value ? Math.max(3, value / most * 100) : 0) + '%';
        return bar;
      })),
      el('div', {class: 'bar-labels', 'aria-hidden': 'true'}, ...['00', '06', '12', '18', '24'].map((text) =>
        el('span', {text}))),
      el('figcaption', {class: 'note', text: 'Time on the air by hour of the day, last 30 days.  Busiest at ' +
        label(busiest) + '.'}));
  }

  function annotationForm(signal) {
    const form = el('form', {class: 'stack'},
      el('label', {}, 'Your name for it', el('input', {name: 'label', maxlength: 200, value: signal.label || ''})),
      el('label', {}, 'Notes', el('textarea', {name: 'notes', rows: 3, maxlength: 4000, text: signal.notes || ''})),
      el('label', {class: 'check'}, el('input', {type: 'checkbox', name: 'ignored', checked: signal.ignored}),
        ' Hide this signal'),
      el('button', {type: 'submit', text: 'Save'}));
    form.addEventListener('submit', async (event) => {
      event.preventDefault();
      const data = new FormData(form);
      try {
        await api('PUT', '/signals/' + signal.id, {label: data.get('label'), notes: data.get('notes'),
          ignored: data.has('ignored')});
        toast('Saved');
        load();
      } catch (e) {
        toast(e.message, true);
      }
    });
    return form;
  }

  // ---- Settings ----
  async function toggleSettings() {
    if (!settingsPanel.hidden) {
      settingsPanel.hidden = true;
      return;
    }
    try {
      showSettings(await api('GET', '/signals/settings'));
    } catch (e) {
      toast(e.message, true);
    }
  }

  function showSettings({settings, tuners}) {
    const names = settings.tuner && !tuners.includes(settings.tuner) ? [settings.tuner, ...tuners] : tuners;
    const ranges = settings.ranges.map((range) => range.minimum / 1e6 + '-' + range.maximum / 1e6).join(', ');
    const form = el('form', {class: 'stack signal-settings'},
      el('label', {class: 'check'}, el('input', {type: 'checkbox', name: 'enabled', checked: settings.enabled}),
        ' Keep a signal log'),
      el('label', {}, 'Tuner, which the signal log keeps for itself', el('select', {name: 'tuner'},
        el('option', {value: '', text: 'Choose a tuner'}),
        ...names.map((value) => el('option', {value, text: value, selected: value === settings.tuner})))),
      el('p', {class: 'note', text: 'Only tuners that are turned on are listed.  The signal log needs one that no ' +
        'channel is using.'}),
      el('label', {}, 'Frequency ranges in MHz', el('input', {name: 'ranges', value: ranges,
        placeholder: '150-162', required: true})),
      el('label', {}, 'Start a new survey every (hours)', el('input', {name: 'sessionHours', type: 'number', min: 1,
        max: 24, value: settings.sessionHours, required: true})),
      el('div', {class: 'filter-buttons'}, el('button', {type: 'submit', text: 'Save'}),
        el('button', {type: 'button', class: 'secondary', text: 'Cancel',
          onclick: () => { settingsPanel.hidden = true; }})));
    form.addEventListener('submit', async (event) => {
      event.preventDefault();
      const data = new FormData(form);
      const parsed = String(data.get('ranges')).split(',').map((text) =>
        text.trim().match(/^(\d+(?:\.\d+)?)\s*-\s*(\d+(?:\.\d+)?)$/));
      if (parsed.some((range) => !range)) {
        toast('Enter the ranges like 150-162, 453-460', true);
        return;
      }
      const button = form.querySelector('button[type=submit]');
      button.disabled = true;
      try {
        await api('PUT', '/signals/settings', {enabled: data.has('enabled'), tuner: data.get('tuner') || null,
          ranges: parsed.map((range) => ({minimum: Math.round(range[1] * 1e6), maximum: Math.round(range[2] * 1e6)})),
          sessionHours: Number(data.get('sessionHours'))});
        settingsPanel.hidden = true;
        toast('Saved');
        load();
      } catch (e) {
        toast(e.message, true);
      } finally {
        button.disabled = false;
      }
    });
    settingsPanel.replaceChildren(form);
    settingsPanel.hidden = false;
  }

  load();
  const timer = setInterval(load, REFRESH_MS);
  return () => {
    disposed = true;
    clearInterval(timer);
  };
}
