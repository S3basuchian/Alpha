playerAt(C,R,T) :- gardRoot(C,R), zero(T).
danger(F,C,R,T) :- frogRoot(F,C,R), zero(T).
playerAt(C2,R2,T) :- playerAt(C,R,T1), next(T1,T), move(T,D), nb(C,R,D,C2,R2), free(C2,R2).
playerAt(C,R,T) :- playerAt(C,R,T1), next(T1,T), move(T,D), nb(C,R,D,C2,R2), wall(C2,R2).
haspos(T) :- playerAt(C,R,T).
danger(F,C,R,T) :- danger(F,C,R,T1), next(T1,T), playerAt(C,R,T).
danger(F,C,R2,T) :- danger(F,C,R,T1), next(T1,T), playerAt(PC,PR,T), R < PR, succ(R,R2).
danger(F,C,R2,T) :- danger(F,C,R,T1), next(T1,T), playerAt(PC,PR,T), R > PR, succ(R2,R).
danger(F,C2,R,T) :- danger(F,C,R,T1), next(T1,T), playerAt(PC,PR,T), C < PC, succ(C,C2).
danger(F,C2,R,T) :- danger(F,C,R,T1), next(T1,T), playerAt(PC,PR,T), C > PC, succ(C2,C).
