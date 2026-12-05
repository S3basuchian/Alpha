% Directed Hamiltonian cycle (graph facts v/1, e/2, start/1). in/2 is the chosen cycle.
in(X,Y) :- e(X,Y), not out(X,Y).
out(X,Y) :- e(X,Y), not in(X,Y).
:- in(X,Y), in(X,Z), Y < Z.
:- in(X,Y), in(Z,Y), X < Z.
hasout(X) :- in(X,Y).
:- v(X), not hasout(X).
hasin(Y) :- in(X,Y).
:- v(Y), not hasin(Y).
reach(X) :- start(X).
reach(Y) :- reach(X), in(X,Y).
:- v(X), not reach(X).
