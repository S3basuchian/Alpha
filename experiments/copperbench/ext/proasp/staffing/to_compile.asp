% Staffing encoding for ProASP (no arithmetic): first/1, notlast/1, nxt/2 are data from to_dumps.py --proasp
c1(R) :- role(R), not c2(R), not c3(R), not c4(R), not c5(R).
c2(R) :- role(R), not c1(R), not c3(R), not c4(R), not c5(R).
c3(R) :- role(R), not c1(R), not c2(R), not c4(R), not c5(R).
c4(R) :- role(R), not c1(R), not c2(R), not c3(R), not c5(R).
c5(R) :- role(R), not c1(R), not c2(R), not c3(R), not c4(R).
:- e(V,W), c1(V), c1(W).
:- e(V,W), c2(V), c2(W).
:- e(V,W), c3(V), c3(W).
:- e(V,W), c4(V), c4(W).
:- e(V,W), c5(V), c5(W).
reach(R,I) :- lead(R), first(I).
pick(R,W) :- reach(R,I), cand(R,I,W), not skip(R,I).
skip(R,I) :- reach(R,I), cand(R,I,W), notlast(I), not pick(R,W).
reach(R,J) :- reach(R,I), skip(R,I), nxt(I,J).
chosen(W) :- pick(R,W).
:- pick(R,W), c1(R), un1(W).
:- pick(R,W), c2(R), un2(W).
:- pick(R,W), c3(R), un3(W).
:- pick(R,W), c4(R), un4(W).
:- pick(R,W), c5(R), un5(W).
:- chosen(X0), chosen(X1), h(X0,X1), chosen(X2), h(X0,X2), h(X1,X2), chosen(X3), h(X0,X3), h(X1,X3), h(X2,X3), chosen(X4), h(X0,X4), h(X1,X4), h(X2,X4), h(X3,X4), chosen(X5), h(X0,X5), h(X1,X5), h(X2,X5), h(X3,X5), h(X4,X5).
