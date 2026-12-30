# Display engine

Runs Phoebus displays (`.bob`) without windows, with their rules and Python scripts unmodified, using Phoebus's own code.
The EPIK8s dashboard draws the result in the browser and sends clicks and typed values back. **Read-only**: it cannot write
PVs of the control system.

    browser ── dashboard backend ── Supervisor ── one Worker per user ── PV web service (reading)
               checks the login     this program   Phoebus + Jython

Phoebus keeps `loc://` PVs and Python modules once per program, so each user gets a process of their own. It ends after five
minutes without an open display.

## Run
Get Phoebus next to this folder, in the version named in `phoebus-version`, and build it with Java 21:

    git clone https://github.com/ControlSystemStudio/phoebus ../phoebus-upstream
    cd ../phoebus-upstream && git checkout <version> && mvn -DskipTests install -pl phoebus-product -am

On a Mac:

    ./run.sh build
    ENGINE_KEY=<16+ characters> PVWS=ws://<host>/pvws/pv ./run.sh <folder with opi/ and deploy/>
    ENGINE_KEY=<the same> test/engine_test.py      # uses display files of the BTF repository

As a container (GitHub builds one for every version tag; the beamline repository, submodules included, goes on `/repo`):

    docker build --build-context phoebus=../phoebus-upstream -t epik8s-opi-engine .
    docker run --read-only --cap-drop ALL --tmpfs /work:uid=1001 --tmpfs /tmp -v <repository>:/repo:ro \
      -e ENGINE_KEY -e PVWS=ws://<host>/pvws/pv -p 127.0.0.1:8790:8790 epik8s-opi-engine

Then give the dashboard backend `OPI_ENGINE_URL` and `OPI_ENGINE_KEY`. Other settings: `Supervisor.java`, `entrypoint.sh`.

## Size
Linux arm64, three displays open per user, one of them a list of ten magnets: about **365 MB per user** and 145 MB for the
supervisor. First display of a user 5 s, later ones 0.3 to 2.5 s. When the memory limit is hit, Linux ends a user's process and
that user has to open the displays again: allow 0.5 GB for each of `ENGINE_USERS`, and more if people browse many displays
(one process that had opened 99 displays held 725 MB).
A user's process that runs out of its own memory (`-Xmx` in `ENGINE_JAVA_OPTS`) ends in the same way. SPARC's launcher, 6000
widgets in ten tabs, takes 125 MB of it while open: with `-Xmx256m` one person can have two of them open, not three.

## What protects what
- Values come from the PV web service; `PvwsSource` sends only "subscribe" and "clear", and Phoebus's EPICS network libraries
  are left out (`skip-jars.txt`). A write is refused and the script gets the error Phoebus would give.
- Scripts are trusted as much as the repository they come from: Python can open files and connections of its own. In a cluster,
  allow this container to reach only the PV web service, best one that does not accept writes.
- Macros in a link are checked, because Phoebus pastes macros into Python code (`Worker.checkMacros`). Displays opened by a
  display keep their macros here, under a key that works for that user only.
- Displays and scripts are read from the repository only, not from web addresses.

## Not there yet
- Writing PVs. Choosing files with the file selector, editing table cells, array widgets, sounds, programs started by a button.
- Files that scripts save go to the user's folder below `ENGINE_WORK`, which is not kept.
- Scripts that open Java windows of their own.
- Phoebus lists its PVs while others change them: a script that walks that list (`SelectionAll.py`) can fail now and then, as on
  the desktop.

## Licence
MIT, see `LICENSE`. The image also contains [Phoebus](https://github.com/ControlSystemStudio/phoebus) unmodified, under its own licence (`/app/lib/PHOEBUS-LICENSE`).
