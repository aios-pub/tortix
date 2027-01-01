# Shell environment for tortix, sourced by login shells (terminal, ssh).
# Processes started by tortix-init already carry these variables.
export PULSE_SERVER="${PULSE_SERVER:-unix:/run/tortix/pulse/native}"
export GTK_IM_MODULE="${GTK_IM_MODULE:-fcitx}"
export QT_IM_MODULE="${QT_IM_MODULE:-fcitx}"
export XMODIFIERS="${XMODIFIERS:-@im=fcitx}"
export SDL_IM_MODULE="${SDL_IM_MODULE:-fcitx}"
