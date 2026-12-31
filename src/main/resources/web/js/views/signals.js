// Signals: a browser for everything that the signal log heard.  A map of the band and quick filters narrow the list,
// and a panel shows one signal.  Doubtful and unidentified detections are kept, but only shown when asked for.
import {api} from '../api.js';
import {bandMap} from '../band-map.js';
import {el, prefs} from '../format.js';
import {DAY_MS, HOUR_MS, activityChart, ago, amount, badge, codeName, csv, dayStrip, duty, listedAs, listingOf,
  mainUser, megahertz, name, percent, place, plural, protocolName, status, statusOf, strengthBar, subtitle, type}
  from '../signal-format.js';

const REFRESH_MS = 60000;
const PAGE = 100;
// Everything is new on the signal log's first day, so only what is first heard after it counts
let newSince = 0;
const isNew = (signal, days) => signal.firstSeen > Math.max(newSince, Date.now() - days * DAY_MS);

// Quick filters: name, what they mean, and the test
const VIEWS = {
  all: ['All signals', 'Everything identified', () => true],
  recent: ['Last hour', 'Heard in the last hour', (s) => Date.now() - s.lastSeen < HOUR_MS],
  new: ['New this week', 'First heard in the last 7 days, after the first day of the log', (s) => isNew(s, 7)],
  unlisted: ['Not listed', 'Radio Reference has nothing on the frequency', (s) => status(s) === 'NOT_LISTED'],
  different: ['Differ from listing', 'Something other than what Radio Reference lists',
    (s) => ['PARTIAL', 'MISMATCH'].includes(status(s))],
  unmonitored: ['Could be monitored', 'Matches a listing, and none of your channels is on it',
    (s) => ['MATCH', 'LIKELY'].includes(status(s)) && !s.channels.length]
};
const SORTS = {
  frequency: (a, b) => a.frequency - b.frequency,
  name: (a, b) => name(a).localeCompare(name(b)) || a.frequency - b.frequency,
  type: (a, b) => type(a).localeCompare(type(b)) || a.frequency - b.frequency,
  activity: (a, b) => duty(b) - duty(a),
  strength: (a, b) => (b.peakSnrDb ?? -1) - (a.peakSnrDb ?? -1),
  lastSeen: (a, b) => b.lastSeen - a.lastSeen
};
// These sort the largest first
const LARGEST_FIRST = ['activity', 'strength', 'lastSeen'];
const GROUPS = {
  none: ['No groups', null],
  place: ['Group by place', (s) => ['MATCH', 'LIKELY'].includes(status(s)) ? place(listingOf(s))?.[0] || 'Unknown place' : 'Unknown users'],
  type: ['Group by type', type],
  band: ['Group by megahertz', (s) => Math.floor(s.frequency / 1e6) + ' MHz']
};

export function mount(container, toast, me) {
  const saved = prefs.get('signals.browser', {});
  const state = {page: null, open: null, text: '', range: null, uncertain: false, limit: PAGE,
    view: VIEWS[saved.view] ? saved.view : 'all', type: saved.type || '',
    sort: SORTS[saved.sort] ? saved.sort : 'frequency', reverse: Boolean(saved.reverse),
    group: GROUPS[saved.group] ? saved.group : 'none'};
  let disposed = false;
  let shown = [];
  let returnFocus = null;
  const canEdit = me.permissions.includes('playlist.write');
  const canConfigure = me.permissions.includes('config.write');

  // ---- Layout ----
  const statusLine = el('p', {class: 'signal-status', role: 'status'});
  const tiles = el('div', {class: 'signal-tiles', role: 'group', 'aria-label': 'Quick filters'});
  const map = bandMap({onOpen: open, onZoom: (range) => change({range})});
  const search = el('input', {type: 'search', placeholder: 'Name, place, frequency, NAC, tone…',
    'aria-label': 'Search signals'});
  const typeSelect = el('select', {'aria-label': 'Type of signal'});
  const groupSelect = el('select', {'aria-label': 'Groups'}, ...Object.entries(GROUPS).map(([value, [text]]) =>
    el('option', {value, text, selected: value === state.group})));
  const count = el('strong');
  const uncertainLine = el('span', {class: 'note'});
  const uncertainButton = el('button', {type: 'button', class: 'link', onclick: () => {
    state.uncertain = !state.uncertain;
    state.limit = PAGE;
    load();
  }});
  const list = el('div', {class: 'signal-list'});
  const panel = el('aside', {class: 'signal-panel', hidden: true, tabindex: '-1', 'aria-label': 'Details'});

  container.append(
    el('section', {class: 'panel'},
      el('h2', {}, 'Signals', el('span', {class: 'spacer'}),
        el('button', {type: 'button', class: 'secondary small', text: 'Download list', onclick: download}),
        el('button', {type: 'button', class: 'secondary small', text: 'Settings', hidden: !canConfigure,
          onclick: openSettings})),
      statusLine, tiles, map.element),
    el('section', {class: 'panel'},
      el('div', {class: 'signal-filters'}, search, typeSelect, groupSelect),
      el('div', {class: 'signal-summary'}, count, el('span', {class: 'spacer'}), uncertainLine, uncertainButton), list),
    panel);

  search.addEventListener('input', () => change({text: search.value.trim().toLowerCase()}));
  typeSelect.addEventListener('change', () => change({type: typeSelect.value}));
  groupSelect.addEventListener('change', () => change({group: groupSelect.value}));

  function change(changes) {
    Object.assign(state, {limit: PAGE}, changes);
    prefs.set('signals.browser', {view: state.view, type: state.type, sort: state.sort, reverse: state.reverse,
      group: state.group});
    draw();
  }

  // ---- Data ----
  async function load() {
    try {
      const [page, current] = await Promise.all([api('GET', '/signals' + (state.uncertain ? '?all=true' : '')),
        api('GET', '/signals/status')]);
      if (!disposed) {
        state.page = page;
        newSince = Math.min(...page.signals.map((signal) => signal.firstSeen)) + DAY_MS;
        showStatus(current);
        draw();
      }
    } catch (e) {
      toast(e.message, true);
    }
  }

  function showStatus(current) {
    let kind = 'on';
    let title = 'Listening';
    let text = 'with ' + current.tuner + ' since ' + new Date(current.since).toLocaleTimeString([],
      {hour: 'numeric', minute: '2-digit'}) + '.';
    if (current.state === 'OFF') {
      [kind, title, text] = ['off', 'Off', canConfigure ? 'Open Settings to choose a tuner and start.' :
        'An administrator can start it.'];
    } else if (current.state === 'WAITING') {
      [kind, title, text] = ['waiting', 'Waiting', (current.message || 'Starting') + '.'];
    } else if (current.message) {
      [kind, title, text] = ['waiting', 'Paused', 'Your channels come first: ' + current.message +
        '.  It continues by itself.'];
    }
    statusLine.className = 'signal-status ' + kind;
    statusLine.replaceChildren(el('strong', {text: title}), ' ' + text + (state.page.referenceAvailable ? '' :
      '  Radio Reference isn’t available, so signals can’t be compared with it.'));
  }

  function searchText(signal) {
    const listing = listingOf(signal);
    return [megahertz(signal.frequency), name(signal), signal.notes, listing?.source, listing?.title, listing?.alphaTag,
      ...signal.channels, ...signal.users.flatMap((user) => [user.protocol, protocolName(user), user.code,
        codeName(user.code), user.vendors])].filter(Boolean).join(' ').toLowerCase();
  }

  // Every filter except the band map's range: the map also shows what is outside it
  function matches(signal) {
    return (!state.type || type(signal) === state.type) && VIEWS[state.view][2](signal) &&
      (!state.text || state.text.split(/\s+/).every((word) => searchText(signal).includes(word)));
  }

  // ---- Drawing ----
  function draw() {
    if (!state.page) {
      return;
    }
    const signals = state.page.signals;
    drawTiles(signals);
    drawTypes(signals);
    const matching = signals.filter(matches);
    map.draw(signals, new Set(matching), state.range, state.open);
    const order = SORTS[state.sort];
    shown = matching.filter((signal) => !state.range || signal.frequency >= state.range[0] &&
      signal.frequency <= state.range[1]).sort((a, b) => state.reverse ? order(b, a) : order(a, b));
    count.textContent = shown.length === signals.length ? plural(shown.length, 'signal') :
      shown.length.toLocaleString() + ' of ' + plural(signals.length, 'signal');
    const {unidentified, doubtful, hidden} = state.page;
    const kept = unidentified + doubtful + hidden;
    uncertainLine.textContent = state.uncertain ? 'Uncertain detections are included.' :
      plural(kept, 'uncertain detection') + ' kept, but not shown.';
    uncertainLine.title = unidentified + ' not identified, ' + doubtful + ' probably wrong, ' + hidden + ' hidden by you';
    uncertainLine.hidden = !kept;
    uncertainButton.hidden = !kept;
    uncertainButton.textContent = state.uncertain ? 'Hide them' : 'Show them';
    drawList();
  }

  function drawTiles(signals) {
    const focused = tiles.contains(document.activeElement);
    tiles.replaceChildren(...Object.entries(VIEWS).map(([key, [label, title, test]]) =>
      el('button', {type: 'button', class: 'signal-tile', title, 'aria-pressed': String(state.view === key),
        onclick: () => change({view: state.view === key ? 'all' : key})},
      el('strong', {text: signals.filter(test).length.toLocaleString()}), el('span', {text: label}))));
    if (focused) {
      tiles.querySelector('[aria-pressed=true]').focus();
    }
  }

  function drawTypes(signals) {
    const counts = new Map(state.type ? [[state.type, 0]] : []);
    signals.forEach((signal) => counts.set(type(signal), (counts.get(type(signal)) || 0) + 1));
    typeSelect.replaceChildren(el('option', {value: '', text: 'All types'}), ...[...counts].sort((a, b) => b[1] - a[1])
      .map(([value, number]) => el('option', {value, text: value + ' (' + number + ')',
        selected: value === state.type})));
  }

  // ---- List ----
  function heading(key, label, kind) {
    const sorted = state.sort === key;
    const descending = LARGEST_FIRST.includes(key) !== state.reverse;
    return el('th', {class: kind, scope: 'col', 'aria-sort': sorted ? (descending ? 'descending' : 'ascending') : null},
      el('button', {type: 'button', class: 'sort', onclick: () => change({sort: key, reverse: sorted && !state.reverse})},
        label, el('span', {'aria-hidden': 'true', text: sorted ? (descending ? ' ▼' : ' ▲') : ''})));
  }

  function drawList() {
    if (!shown.length) {
      const filtered = state.page.signals.length > 0;
      list.replaceChildren(el('div', {class: 'signal-empty'}, el('p', {text: filtered ?
        'No signals match these filters.' : 'Nothing identified yet.  Signals show here a few minutes after the ' +
        'signal log starts.'}), filtered ? el('button', {type: 'button', class: 'secondary', text: 'Clear filters',
        onclick: clearFilters}) : null));
      return;
    }
    const group = GROUPS[state.group][1];
    let visible = shown;
    let bodies;
    if (group) {
      // A group is shown whole, so its count is right
      const groups = new Map();
      shown.forEach((signal) => groups.set(group(signal), [...(groups.get(group(signal)) || []), signal]));
      bodies = [...groups].sort((a, b) => a[0].localeCompare(b[0], undefined, {numeric: true}))
        .map(([key, signals]) => el('tbody', {}, el('tr', {class: 'signal-group'}, el('th', {colspan: 8,
          scope: 'colgroup'}, key + ' ', el('span', {class: 'note', text: signals.length}))), ...signals.map(row)));
    } else {
      visible = shown.slice(0, state.limit);
      bodies = [el('tbody', {}, ...visible.map(row))];
    }
    list.replaceChildren(el('table', {class: 'signals'},
      el('thead', {}, el('tr', {}, heading('frequency', 'MHz'), heading('name', 'Who'), heading('type', 'Signal'),
        el('th', {scope: 'col', text: 'Radio Reference'}), el('th', {scope: 'col', text: 'Time of day'}),
        heading('activity', 'On air', 'num'), heading('strength', 'Strength'), heading('lastSeen', 'Last heard'))),
      ...bodies));
    if (visible.length < shown.length) {
      list.append(el('button', {type: 'button', class: 'secondary more', text: 'Show ' +
        Math.min(2 * PAGE, shown.length - visible.length) + ' more', onclick: () => {
        state.limit += 2 * PAGE;
        drawList();
      }}));
    }
  }

  function row(signal) {
    const user = mainUser(signal);
    const others = signal.users.filter((other) => !other.doubtful).length - 1;
    const classes = [signal.quality !== 'RELIABLE' || signal.ignored ? 'uncertain' : '',
      state.open === signal.id ? 'selected' : ''].filter(Boolean).join(' ');
    const element = el('tr', {class: classes || null, 'data-id': signal.id},
      el('td', {class: 'signal-frequency'}, el('button', {type: 'button', class: 'link',
        text: megahertz(signal.frequency), 'aria-label': megahertz(signal.frequency) + ' megahertz, ' + name(signal)})),
      el('td', {class: 'signal-who'}, el('div', {class: 'signal-name'}, el('span', {text: name(signal)}),
        signal.channels.length ? el('span', {class: 'chip on', text: 'Monitored',
          title: 'Your channel: ' + signal.channels.join(', ')}) : null,
        isNew(signal, 1) ? el('span', {class: 'chip', text: 'New',
          title: 'First heard ' + ago(signal.firstSeen)}) : null),
      el('div', {class: 'note', text: subtitle(signal)})),
      el('td', {class: 'signal-type'}, el('div', {text: user ? protocolName(user) : 'Unidentified'}),
        el('div', {class: 'note', text: [codeName(user?.code), others > 0 ? 'and ' + others + ' more' : null]
          .filter(Boolean).join(' ')})),
      el('td', {class: 'signal-listed'}, badge(listingOf(signal))),
      el('td', {class: 'signal-day'}, dayStrip(signal.daily)),
      el('td', {class: 'num signal-duty', text: percent(duty(signal)), title: amount(signal.activeMs) + ' of ' +
        amount(signal.observedMs) + ' listened'}),
      el('td', {class: 'signal-strength'}, strengthBar(signal.peakSnrDb)),
      el('td', {class: 'nowrap signal-last', text: ago(signal.lastSeen),
        title: new Date(signal.lastSeen).toLocaleString()}));
    element.addEventListener('click', () => open(signal.id));
    return element;
  }

  function clearFilters() {
    search.value = '';
    change({view: 'all', type: '', text: '', range: null});
  }

  function download() {
    const link = el('a', {download: 'signals.csv', href: URL.createObjectURL(new Blob([csv(shown)],
      {type: 'text/csv'}))});
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 10000);
  }

  // ---- Panel ----
  function showPanel(...content) {
    if (panel.hidden) {
      returnFocus = document.activeElement;
    }
    panel.replaceChildren(...content);
    panel.hidden = false;
    panel.scrollTop = 0;
    panel.focus({preventScroll: true});
  }

  function closePanel() {
    panel.hidden = true;
    markOpen(null);
    (returnFocus?.isConnected ? returnFocus : search).focus({preventScroll: true});
  }

  function closeButton() {
    return el('button', {type: 'button', class: 'secondary small', text: 'Close', onclick: closePanel});
  }

  function markOpen(id) {
    state.open = id;
    list.querySelectorAll('tr[data-id]').forEach((element) =>
      element.classList.toggle('selected', element.dataset.id === String(id)));
    if (state.page) {
      map.draw(state.page.signals, new Set(state.page.signals.filter(matches)), state.range, id);
    }
  }

  async function open(id) {
    markOpen(id);
    try {
      const signal = await api('GET', '/signals/' + id);
      if (!disposed && state.open === id) {
        showPanel(...signalPanel(signal));
      }
    } catch (e) {
      markOpen(null);
      toast(e.message, true);
    }
  }

  function step(offset) {
    const next = shown[shown.findIndex((signal) => signal.id === state.open) + offset];
    if (next) {
      open(next.id);
      list.querySelector('tr[data-id="' + next.id + '"]')?.scrollIntoView({block: 'nearest'});
    }
  }

  function signalPanel(signal) {
    const index = shown.findIndex((other) => other.id === signal.id);
    const reliable = signal.users.filter((user) => !user.doubtful);
    const doubtful = signal.users.filter((user) => user.doubtful);
    const certain = signal.quality === 'RELIABLE';
    return [
      el('div', {class: 'panel-bar'},
        el('button', {type: 'button', class: 'secondary small', text: 'Previous', disabled: index <= 0,
          onclick: () => step(-1)}),
        el('button', {type: 'button', class: 'secondary small', text: 'Next',
          disabled: index < 0 || index >= shown.length - 1, onclick: () => step(1)}),
        el('span', {class: 'spacer'}), closeButton()),
      el('div', {}, el('div', {class: 'panel-frequency'}, megahertz(signal.frequency), el('span', {text: ' MHz'})),
        el('h3', {text: name(signal)}), certain ? el('p', {class: 'note', text: subtitle(signal)}) : null),
      certain ? null : doubtBlock(signal),
      ...(signal.users.length ? (reliable.length ? reliable : doubtful).map((user) => userBlock(user, signal)) :
        [listingBlock(signal.listing)]),
      reliable.length && doubtful.length ? el('p', {class: 'note', text: 'Also taken for ' +
        doubtful.map(protocolName).join(' and ') + ', probably by mistake.'}) : null,
      activityChart(signal.activity),
      definitions([
        ['Your channel', signal.channels.join(', ') || 'None'],
        ['On air', percent(duty(signal)) + ' of the time (' + amount(signal.activeMs) + ' of ' +
          amount(signal.observedMs) + ' listened)'],
        ['Strength', signal.peakSnrDb === null ? '' : Math.round(signal.peakSnrDb) + ' dB above the noise at best'],
        ['Width', signal.bandwidth ? (signal.bandwidth / 1000).toFixed(1) + ' kHz' : ''],
        ['First heard', new Date(signal.firstSeen).toLocaleString()],
        ['Last heard', new Date(signal.lastSeen).toLocaleString()]]),
      canEdit ? annotationForm(signal) : signal.notes ? el('p', {text: signal.notes}) : null
    ].filter(Boolean);
  }

  function doubtBlock(signal) {
    const related = signal.relatedFrequency && state.page.signals.find((other) =>
      other.measuredFrequency === signal.relatedFrequency);
    return el('div', {class: 'signal-doubt'}, el('strong', {text: signal.quality === 'DOUBTFUL' ?
      'Probably not what it seems' : 'Not identified'}), signal.doubt ? el('div', {text: signal.doubt + '.'}) : null,
    related ? el('button', {type: 'button', class: 'link', text: 'Open ' + megahertz(related.frequency) + ' MHz',
      onclick: () => open(related.id)}) : null);
  }

  function definitions(items) {
    return el('dl', {}, ...items.filter(([, value]) => value).flatMap(([label, value]) =>
      [el('dt', {text: label}), el('dd', {text: value})]));
  }

  function userBlock(user, signal) {
    return el('div', {class: 'signal-user'},
      el('h4', {text: [protocolName(user), codeName(user.code)].filter(Boolean).join(' · ')}), listingBlock(user.listing),
      el('details', {}, el('summary', {text: 'Technical details'}), definitions([['Protocol', user.protocol],
        ['Type', user.channelType], ['Vendor', user.vendors], ['Signaling', user.signaling.join(', ')],
        ...Object.entries(user.details), ['Identified', plural(user.times, 'time') + ', last ' +
          new Date(user.lastSeen).toLocaleString()]])),
      canEdit ? el('button', {type: 'button', class: 'secondary small', text: 'Create a channel…',
        onclick: () => openChannelForm(signal, user)}) : null);
  }

  // ---- New channel ----
  async function openChannelForm(signal, user) {
    try {
      const [drafts, aliasLists] = await Promise.all([api('GET', '/signals/' + signal.id + '/channels'),
        api('GET', '/alias-lists')]);
      const draft = drafts.find((item) => item.protocol === user.protocol && item.code === user.code);
      if (!draft) {
        toast('sdrtrunk has no decoder for ' + protocolName(user), true);
        return;
      }
      showPanel(el('div', {class: 'panel-bar'}, el('button', {type: 'button', class: 'secondary small', text: 'Back',
        onclick: () => open(signal.id)}), el('span', {class: 'spacer'}), closeButton()),
      el('h3', {text: 'New channel'}), channelForm(signal, user, draft, aliasLists.items.map((list) => list.name)));
    } catch (e) {
      toast(e.message, true);
    }
  }

  function channelForm(signal, user, draft, aliasLists) {
    const check = (key, text, checked) => el('label', {class: 'check'}, el('input', {type: 'checkbox', name: key,
      checked}), ' ' + text);
    const listing = user.listing;
    const suggested = signal.label || (statusOf(listing) === 'MATCH' ? listedAs(listing) :
      [place(listing)?.[0], megahertz(draft.config.source.frequency), protocolName(user)].filter(Boolean).join(' '));
    const form = el('form', {class: 'stack'},
      el('p', {class: 'note', text: 'Decodes ' + [protocolName(user), codeName(user.code)].filter(Boolean).join(', ') +
        '.  ' + (signal.channels.length ? signal.channels.join(' and ') + ' is already on this frequency, and keeps ' +
        'running next to it.' : '')}),
      el('label', {}, 'Name', el('input', {name: 'name', required: true, maxlength: 200, value: suggested})),
      el('label', {}, 'Frequency in MHz', el('input', {name: 'frequency', required: true, inputmode: 'decimal',
        pattern: '[0-9]+(\\.[0-9]+)?', value: (draft.config.source.frequency / 1e6).toFixed(5)})),
      el('label', {}, 'System', el('input', {name: 'system', value: draft.config.system || ''})),
      el('label', {}, 'Site', el('input', {name: 'site', value: place(listing)?.[0] || ''})),
      el('label', {}, 'Alias list', el('select', {name: 'aliasList'}, el('option', {value: '', text: 'None'}),
        ...aliasLists.map((value) => el('option', {value, text: value})))),
      draft.filter ? check('filter', 'Only hear signals with ' + codeName(draft.filter).replace(/^Tone/, 'tone'), true) :
        null,
      check('record', 'Record its calls', true),
      check('autoStart', 'Start it whenever sdrtrunk starts', true),
      check('start', 'Start it now', true),
      el('button', {type: 'submit', text: 'Create channel'}));
    form.addEventListener('submit', async (event) => {
      event.preventDefault();
      const data = new FormData(form);
      const text = (key) => String(data.get(key)).trim();
      const config = structuredClone(draft.config);
      Object.assign(config, {id: null, name: text('name'), system: text('system') || null, site: text('site') || null,
        aliasList: text('aliasList') || null, autoStart: data.has('autoStart'), autoAddTalkerAliases: false});
      config.source.frequency = Math.round(Number(text('frequency')) * 1e6);
      if (!data.has('filter') && draft.filter) {
        config.decode.squelchDecoder = [];
      }
      if (!data.has('record')) {
        config.record.recorder = [];
      }
      const button = form.querySelector('button[type=submit]');
      button.disabled = true;
      let created;
      try {
        created = await api('POST', '/channels', config);
      } catch (e) {
        toast(e.message, true);
        button.disabled = false;
        return;
      }
      try {
        if (data.has('start')) {
          await api('POST', '/channels/' + created.id + '/start');
        }
        toast(created.name + (data.has('start') ? ' is running' : ' is in your playlist'));
      } catch (e) {
        toast(created.name + ' is in your playlist, but it didn’t start: ' + e.message, true);
      }
      await load();
      open(signal.id);
    });
    return form;
  }

  function listingBlock(listing) {
    if (!listing) {
      return null;
    }
    const lines = [
      listing.title ? listedAs(listing) + (listing.alphaTag ? ' (' + listing.alphaTag + ')' : '') : null,
      [listing.mode, listing.use, listing.tone].filter(Boolean).join(' · '),
      [listing.source, listing.distanceKm === null ? null : Math.round(listing.distanceKm * 0.621371) + ' miles away']
        .filter(Boolean).join(' · '),
      listing.differences.length ? 'Differs: ' + listing.differences.join('; ') : null
    ].filter(Boolean);
    return el('div', {class: 'signal-listing'}, badge(listing), ...lines.map((text) => el('div', {text})));
  }

  function annotationForm(signal) {
    const form = el('form', {class: 'stack signal-user'}, el('h4', {text: 'Your notes'}),
      el('label', {}, 'Name', el('input', {name: 'label', maxlength: 200, value: signal.label || ''})),
      el('label', {}, 'Notes', el('textarea', {name: 'notes', rows: 3, maxlength: 4000, text: signal.notes || ''})),
      el('label', {class: 'check'}, el('input', {type: 'checkbox', name: 'ignored', checked: signal.ignored}),
        ' Hide this signal from the list'),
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
  async function openSettings() {
    try {
      const settings = await api('GET', '/signals/settings');
      markOpen(null);
      showPanel(el('div', {class: 'panel-bar'}, el('h3', {text: 'Signal log settings'}), el('span', {class: 'spacer'}),
        closeButton()), settingsForm(settings));
    } catch (e) {
      toast(e.message, true);
    }
  }

  function settingsForm({settings, tuners}) {
    const names = settings.tuner && !tuners.includes(settings.tuner) ? [settings.tuner, ...tuners] : tuners;
    const ranges = settings.ranges.map((range) => range.minimum / 1e6 + '-' + range.maximum / 1e6).join(', ');
    const form = el('form', {class: 'stack'},
      el('label', {}, 'Tuner', el('select', {name: 'tuner', required: true},
        el('option', {value: '', text: 'Choose a tuner'}),
        ...names.map((value) => el('option', {value, text: value, selected: value === settings.tuner})))),
      el('p', {class: 'note', text: 'The signal log keeps this tuner for itself, so choose one that no channel uses.'}),
      el('label', {}, 'Frequency ranges in MHz', el('input', {name: 'ranges', value: ranges,
        placeholder: '150-162', required: true})),
      el('p', {class: 'note', text: 'Separate several with commas.  A narrower range is listened to more often.'}),
      el('label', {}, 'Identify signals again every (hours)', el('input', {name: 'sessionHours', type: 'number', min: 1,
        max: 24, value: settings.sessionHours, required: true})),
      el('div', {class: 'filter-buttons'},
        el('button', {type: 'submit', text: settings.enabled ? 'Save and restart' : 'Save and start'}),
        settings.enabled ? el('button', {type: 'submit', class: 'secondary', value: 'stop', text: 'Stop listening'}) :
          null));
    form.addEventListener('submit', async (event) => {
      event.preventDefault();
      const enabled = event.submitter?.value !== 'stop';
      const data = new FormData(form);
      const parsed = String(data.get('ranges')).split(',').map((text) =>
        text.trim().match(/^(\d+(?:\.\d+)?)\s*-\s*(\d+(?:\.\d+)?)$/));
      if (parsed.some((range) => !range)) {
        toast('Enter the ranges like 150-162, 453-460', true);
        return;
      }
      const buttons = form.querySelectorAll('button');
      buttons.forEach((button) => { button.disabled = true; });
      try {
        await api('PUT', '/signals/settings', {enabled, tuner: data.get('tuner') || null,
          ranges: parsed.map((range) => ({minimum: Math.round(range[1] * 1e6), maximum: Math.round(range[2] * 1e6)})),
          sessionHours: Number(data.get('sessionHours'))});
        toast(enabled ? 'The signal log is starting' : 'The signal log stopped');
        closePanel();
        load();
      } catch (e) {
        toast(e.message, true);
      } finally {
        buttons.forEach((button) => { button.disabled = false; });
      }
    });
    return form;
  }

  function closeOnEscape(event) {
    if (event.key === 'Escape' && !panel.hidden) {
      closePanel();
    }
  }

  document.addEventListener('keydown', closeOnEscape);
  load();
  const timer = setInterval(load, REFRESH_MS);
  return () => {
    disposed = true;
    clearInterval(timer);
    map.dispose();
    document.removeEventListener('keydown', closeOnEscape);
  };
}
