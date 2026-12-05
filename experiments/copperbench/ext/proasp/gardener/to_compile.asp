move(T,D) :- step(T), dir(D), not nmove(T,D).
nmove(T,D) :- step(T), dir(D), not move(T,D).
:- move(T,D1), move(T,D2), D1 != D2.
hasmove(T) :- move(T,D).
:- step(T), not hasmove(T).
:- step(T), not haspos(T).
:- playerAt(C,R,T), danger(F,C,R,T).
