// Has writes to closed pipes or sockets fail with EPIPE rather than kill us.
//
// SIGPIPE is handled rather than ignored, as ignored signals are inherited by the programs we run
// (sub-processes, execve), while handlers are reset to the default. This is in C, so that
// no Scala code, that may wait for the garbage collector, runs in a signal handler.

#ifndef _WIN32

// sigaction isn't part of standard C, that Scala Native compiles C files as
#define _DEFAULT_SOURCE

#include <signal.h>
#include <string.h>

static void coursier_on_sigpipe(int signum) { (void)signum; }

void coursier_handle_sigpipe(void) {
  struct sigaction action;
  memset(&action, 0, sizeof(action));
  action.sa_handler = coursier_on_sigpipe;
  action.sa_flags = SA_RESTART;
  sigemptyset(&action.sa_mask);
  sigaction(SIGPIPE, &action, NULL);
}

#else

void coursier_handle_sigpipe(void) {}

#endif
