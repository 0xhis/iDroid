// SPDX-License-Identifier: GPL-3.0-or-later

// Mach semaphores: the answers of create, wait, signal and destroy.
#include <mach/mach.h>
#include <mach/semaphore.h>
#include <pthread.h>
#include <stdint.h>

#include "abi.h"

static void* waiter(void* arg) {
  return (void*)(uintptr_t)semaphore_timedwait((semaphore_t)(uintptr_t)arg, (mach_timespec_t){5, 0});
}

int main(void) {
  mach_port_t self = mach_task_self();
  const mach_timespec_t now = {0, 0};
  semaphore_t sem = MACH_PORT_NULL;
  REC("create value -1", "kr=%d", semaphore_create(self, &sem, SYNC_POLICY_FIFO, -1));
  // Which policies there are.
  static const int policies[] = {1, 2, 3, 4, 5, 6, 7, 8, 16, 99, -1};
  for (unsigned i = 0; i < sizeof policies / sizeof policies[0]; ++i) {
    char key[32];
    snprintf(key, sizeof key, "create policy %d", policies[i]);
    semaphore_t s = MACH_PORT_NULL;
    kern_return_t kr = semaphore_create(self, &s, policies[i], 0);
    REC(key, "kr=%d", kr);
    if (!kr) semaphore_destroy(self, s);
  }
  REC("create value 0", "kr=%d", semaphore_create(self, &sem, SYNC_POLICY_FIFO, 0));
  REC("timedwait at 0", "kr=%d", semaphore_timedwait(sem, now));
  REC("signal", "kr=%d", semaphore_signal(sem));
  REC("timedwait at 1", "kr=%d", semaphore_timedwait(sem, now));
  REC("signal_all, nobody waiting", "kr=%d", semaphore_signal_all(sem));
  REC("timedwait after signal_all", "kr=%d", semaphore_timedwait(sem, now));
  REC("signal a port that is no semaphore", "kr=%d", semaphore_signal(self));

  // Two waiters, then signal_all: both wake, and no count is left.
  pthread_t t1, t2;
  void *r1 = NULL, *r2 = NULL;
  pthread_create(&t1, NULL, waiter, (void*)(uintptr_t)sem);
  pthread_create(&t2, NULL, waiter, (void*)(uintptr_t)sem);
  usleep(300000);
  REC("signal_all, two waiting", "kr=%d", semaphore_signal_all(sem));
  pthread_join(t1, &r1);
  pthread_join(t2, &r2);
  REC("the two waiters", "kr=%d kr=%d", (int)(uintptr_t)r1, (int)(uintptr_t)r2);
  REC("timedwait after waking them", "kr=%d", semaphore_timedwait(sem, now));

  // A waiter when the semaphore is destroyed.
  pthread_create(&t1, NULL, waiter, (void*)(uintptr_t)sem);
  usleep(300000);
  REC("destroy, one waiting", "kr=%d", semaphore_destroy(self, sem));
  pthread_join(t1, &r1);
  REC("the waiter of a destroyed one", "kr=%d", (int)(uintptr_t)r1);
  REC("signal a destroyed one", "kr=%d", semaphore_signal(sem));
  REC("destroy again", "kr=%d", semaphore_destroy(self, sem));
  ABI_END();
  return 0;
}
