"""Offline model of the released native bulk handoff, not an Android integration test."""
from dataclasses import dataclass


@dataclass(frozen=True)
class Job:
    name: str
    pending: bool = True
    hold: bool = False
    error: str | None = None
    owner_matches: bool = True


class ReleasedNativeHandoff:
    def __init__(self):
        self.first_enqueued = False
        self.current = None
        self.pending = []

    def enqueue(self, job):
        self.pending.append(job)
        if not self.first_enqueued:
            self.first_enqueued = True
            self.start(job)

    def start(self, job):
        self.current = job
        self.pending.remove(job)

    def finish(self, error=None):
        self.current = None
        if error is None:
            next_job = next((j for j in self.pending if j.pending and not j.hold
                             and j.error is None and j.owner_matches), None)
            if next_job is not None:
                self.start(next_job)


def main():
    first, later = Job('first'), Job('later')
    late = ReleasedNativeHandoff()
    late.enqueue(first)
    late.finish()
    late.enqueue(later)
    assert late.current is None and late.pending == [later]
    print('Reproduced in model: eligible native batch arrives after last worker scan and remains pending')

    early = ReleasedNativeHandoff()
    early.enqueue(first)
    early.enqueue(later)
    early.finish()
    assert early.current == later
    print('Control: enqueue before final scan starts the next native batch')

    blocked = ReleasedNativeHandoff()
    blocked.enqueue(first)
    for job in (Job('paused', error='Paused'), Job('delivery held', hold=True),
                Job('other account', owner_matches=False)):
        blocked.enqueue(job)
    blocked.finish()
    assert blocked.current is None and len(blocked.pending) == 3
    print('Control: paused, held and wrong-account native jobs remain queued in the model')
    print('Restricted jobs are outside the model; no dispatcher changes or real transfers tested')


if __name__ == '__main__':
    main()
