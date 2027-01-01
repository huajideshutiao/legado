df -h /
swap=$(sudo mktemp /legado-swap.XXXXXXXX)
sudo dd if=/dev/zero of="$swap" bs=1M count=12288 oflag=direct
sudo mkswap "$swap"
sudo swapon "$swap"

stdbuf -oL free -m -s 30 &
memory_monitor=$!
trap 'kill "$memory_monitor"; df -h /' EXIT
