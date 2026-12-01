import Java from 'frida-java-bridge';
Java.perform(function () {
  send({ s: 'enter' });
  setTimeout(function () { send({ s: 'timer-500' }); }, 500);
  var n = 0;
  function tick() { n++; send({ s: 'tick', n: n }); if (n < 3) setTimeout(tick, 400); }
  setTimeout(tick, 300);
  send({ s: 'scheduled-all', hasSetTimeout: typeof setTimeout });
});
